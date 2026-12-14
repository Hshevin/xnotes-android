#include "xnotes_native.h"
#include "public/fpdfview.h"
#include "public/fpdf_doc.h"
#include "public/fpdf_edit.h"
#include "public/fpdf_text.h"

#include <algorithm>
#include <array>
#include <climits>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <mutex>
#include <new>
#include <set>
#include <string>
#include <type_traits>
#include <vector>

namespace {
struct Document {
    FPDF_DOCUMENT pdf;
    std::vector<std::pair<int, FPDF_PAGE>> pages;
};
std::once_flag initialized;

template <typename Load>
Document *openDocument(size_t extraBytes, Load load) {
    std::call_once(initialized, [] {
        FPDF_LIBRARY_CONFIG config{};
        config.version = 2;
        FPDF_InitLibraryWithConfig(&config);
    });
    void *storage = std::malloc(sizeof(Document) + extraBytes);
    if (!storage) return nullptr;
    auto *doc = new (storage) Document{};
    doc->pdf = load(doc + 1);
    if (doc->pdf) return doc;
    doc->~Document();
    std::free(doc);
    return nullptr;
}

constexpr size_t kPageCache = 4;

// Page index, loaded (its content parsed) at most once while it stays in the cache.
FPDF_PAGE GetPage(Document* doc, int index) {
    auto& pages = doc->pages;
    for (size_t i = 0; i < pages.size(); ++i) {
        if (pages[i].first != index) continue;
        const auto hit = pages[i];
        pages.erase(pages.begin() + i);
        pages.push_back(hit);
        return hit.second;
    }
    FPDF_PAGE page = FPDF_LoadPage(doc->pdf, index);
    if (!page) return nullptr;
    if (pages.size() == kPageCache) {
        FPDF_ClosePage(pages.front().second);
        pages.erase(pages.begin());
    }
    pages.emplace_back(index, page);
    return page;
}

// Page index if the cache holds it, without making it the most recent; else null.
FPDF_PAGE CachedPage(Document* doc, int index) {
    for (const auto& p : doc->pages) {
        if (p.first == index) return p.second;
    }
    return nullptr;
}

// Maps page user space to display points: top-left origin, /Rotate applied.
struct DisplayMap {
    double a = 1, b = 0, c = 0, d = 1, e = 0, f = 0;

    void Apply(double x, double y, float* ox, float* oy) const {
        *ox = static_cast<float>(a * x + c * y + e);
        *oy = static_cast<float>(b * x + d * y + f);
    }
};

// The map PDFium renders with when the page is shown turn more quarter turns clockwise than its
// /Rotate says, sampled from FPDF_PageToDevice at 1/1024 pt.
DisplayMap MapFor(FPDF_PAGE page, int turn) {
    constexpr double kScale = 1024;
    DisplayMap m;
    FS_RECTF box{};
    const double bw = FPDF_GetPageBoundingBox(page, &box) ? box.right - box.left : 0;
    const double bh = box.top - box.bottom;
    const double w = FPDF_GetPageWidthF(page) * kScale;
    const double h = FPDF_GetPageHeightF(page) * kScale;
    if (bw <= 0 || bh <= 0 || !(w >= 1 && w <= INT_MAX && h >= 1 && h <= INT_MAX)) return m;
    // A quarter turn lays the page across, so the box it fills has its sides swapped.
    const bool across = turn % 2 == 1;
    const int sx = static_cast<int>(std::lround(across ? h : w));
    const int sy = static_cast<int>(std::lround(across ? w : h));
    int x0, y0, x1, y1, x2, y2;
    if (!FPDF_PageToDevice(page, 0, 0, sx, sy, turn, box.left, box.bottom, &x0, &y0) ||
        !FPDF_PageToDevice(page, 0, 0, sx, sy, turn, box.right, box.bottom, &x1, &y1) ||
        !FPDF_PageToDevice(page, 0, 0, sx, sy, turn, box.left, box.top, &x2, &y2)) return m;
    m.a = (x1 - x0) / (bw * kScale);
    m.b = (y1 - y0) / (bw * kScale);
    m.c = (x2 - x0) / (bh * kScale);
    m.d = (y2 - y0) / (bh * kScale);
    m.e = x0 / kScale - m.a * box.left - m.c * box.bottom;
    m.f = y0 / kScale - m.b * box.left - m.d * box.bottom;
    return m;
}

// The display box (l, t, r, b) around the user-space points xs, ys.
std::array<float, 4> Box(const DisplayMap& map, const float* xs, const float* ys, int n) {
    float l = 0, t = 0, r = 0, b = 0;
    for (int i = 0; i < n; ++i) {
        float x, y;
        map.Apply(xs[i], ys[i], &x, &y);
        l = i ? std::min(l, x) : x;
        t = i ? std::min(t, y) : y;
        r = i ? std::max(r, x) : x;
        b = i ? std::max(b, y) : y;
    }
    return {l, t, r, b};
}

// m, then n, in PDF's row-vector order.
FS_MATRIX Concat(const FS_MATRIX& m, const FS_MATRIX& n) {
    return {m.a * n.a + m.b * n.c,       m.a * n.b + m.b * n.d,
            m.c * n.a + m.d * n.c,       m.c * n.b + m.d * n.d,
            m.e * n.a + m.f * n.c + n.e, m.e * n.b + m.f * n.d + n.f};
}

// Appends obj's display box (l, t, r, b) when it is an image, or those of the images inside it
// when it is a form XObject; to_page maps the space obj sits in to page space. PDFium parses
// forms at most 40 deep, which bounds the recursion.
void AddImages(FPDF_PAGEOBJECT obj, const FS_MATRIX& to_page, const DisplayMap& map, float w,
               float h, std::vector<float>* out) {
    FS_MATRIX m;
    if (!FPDFPageObj_GetMatrix(obj, &m)) return;
    const FS_MATRIX u = Concat(m, to_page);
    switch (FPDFPageObj_GetType(obj)) {
        case FPDF_PAGEOBJ_IMAGE: {
            // u maps the unit square to page space; the box is clipped to the page.
            const float xs[] = {u.e, u.a + u.e, u.c + u.e, u.a + u.c + u.e};
            const float ys[] = {u.f, u.b + u.f, u.d + u.f, u.b + u.d + u.f};
            auto box = Box(map, xs, ys, 4);
            box[0] = std::max(box[0], 0.f);
            box[1] = std::max(box[1], 0.f);
            box[2] = std::min(box[2], w);
            box[3] = std::min(box[3], h);
            if (box[2] > box[0] && box[3] > box[1]) out->insert(out->end(), box.begin(), box.end());
            break;
        }
        case FPDF_PAGEOBJ_FORM: {
            const int count = FPDFFormObj_CountObjects(obj);
            for (int i = 0; i < count; ++i) AddImages(FPDFFormObj_GetObject(obj, i), u, map, w, h, out);
            break;
        }
    }
}

// PageText's flag bits.
constexpr int8_t kTextGenerated = 1;
constexpr int8_t kTextHyphen = 2;
constexpr int8_t kTextUnmapped = 4;

// The codepoint PageText keeps for what FPDFText_GetUnicode gave: 0 for the markers PDFium leaves
// out of its own text, U+FFFD for a value no character has.
int32_t Codepoint(unsigned int u, bool hyphen) {
    // PDFium swaps a hyphen that ends a line, a hyphen-minus or soft hyphen, for U+0002.
    if (hyphen) return '-';
    switch (u) {
        case 0x2: case 0x3: case 0x93: case 0x94: case 0x96: case 0x97: case 0x98: case 0xFFFE:
            return 0;
        default:
            break;
    }
    if (u > 0x10FFFF || (u >= 0xD800 && u <= 0xDFFF)) return 0xFFFD;
    return static_cast<int32_t>(u);
}

// The text page of page. PDFium groups and orders a line's words in display space, reversing them
// on a page turned upside down, so it reads the page unturned; the boxes it gives are in page space.
FPDF_TEXTPAGE LoadTextPage(FPDF_PAGE page) {
    const int rotation = FPDFPage_GetRotation(page);
    if (rotation > 0) FPDFPage_SetRotation(page, 0);
    FPDF_TEXTPAGE text = FPDFText_LoadPage(page);
    if (rotation > 0) FPDFPage_SetRotation(page, rotation);
    return text;
}

// Reads a text page's characters as PageText keeps them, in order from the first.
class CharReader {
  public:
    explicit CharReader(FPDF_TEXTPAGE text) : text_(text), count_(std::max(FPDFText_CountChars(text), 0)) {}

    int count() const { return count_; }

    // Character i's codepoint and kText* bits, for i = 0, 1, ... in turn.
    void Read(int i, int32_t* codepoint, int8_t* flags) {
        const bool generated = FPDFText_IsGenerated(text_, i) == 1;
        const bool hyphen = FPDFText_IsHyphen(text_, i) == 1;
        // A /ToUnicode entry beyond the BMP comes as two characters, its UTF-16 halves; the
        // first gets the whole codepoint, the second none.
        unsigned int u = low_taken_ ? 0 : FPDFText_GetUnicode(text_, i);
        low_taken_ = false;
        if (u >= 0xD800 && u <= 0xDBFF && i + 1 < count_) {
            const unsigned int low = FPDFText_GetUnicode(text_, i + 1);
            if (low >= 0xDC00 && low <= 0xDFFF) {
                u = 0x10000 + ((u - 0xD800) << 10) + (low - 0xDC00);
                low_taken_ = true;
            }
        }
        *codepoint = Codepoint(u, hyphen);
        *flags = static_cast<int8_t>((generated ? kTextGenerated : 0) | (hyphen ? kTextHyphen : 0) |
                                    (FPDFText_HasUnicodeMapError(text_, i) == 1 ? kTextUnmapped : 0));
    }

  private:
    FPDF_TEXTPAGE text_;
    int count_;
    bool low_taken_ = false;
};

// How far a glyph set with matrix m is turned, in degrees clockwise as displayed, in [0, 360);
// float noise is snapped to the nearest quarter turn.
float DisplayAngle(const DisplayMap& map, const FS_MATRIX& m) {
    const double dx = map.a * m.a + map.c * m.b;
    const double dy = map.b * m.a + map.d * m.b;
    double deg = std::atan2(dy, dx) * (180 / 3.14159265358979323846);
    if (deg < 0) deg += 360;
    const double quarter = std::round(deg / 90) * 90;
    if (std::fabs(deg - quarter) < 0.01) deg = quarter == 360 ? 0 : quarter;
    return deg == 0 ? 0.f : static_cast<float>(deg);
}

// The page bookmark b opens, from its /Dest or its GoTo action; -1 for none.
int BookmarkPage(FPDF_DOCUMENT pdf, FPDF_BOOKMARK b) {
    FPDF_DEST dest = FPDFBookmark_GetDest(pdf, b);
    if (!dest) {
        FPDF_ACTION action = FPDFBookmark_GetAction(b);
        if (action && FPDFAction_GetType(action) == PDFACTION_GOTO) dest = FPDFAction_GetDest(pdf, action);
    }
    return dest ? FPDFDest_GetDestPageIndex(pdf, dest) : -1;
}

}  // namespace

void *xn_pdf_open(const void *bytes, int length, const char *password) {
    if (!bytes || length <= 0) return nullptr;
    return openDocument(length, [=](void *storage) {
        std::memcpy(storage, bytes, length);
        return FPDF_LoadMemDocument64(storage, length, password);
    });
}

void *xn_pdf_open_file(const char *path, const char *password) {
    if (!path) return nullptr;
    return openDocument(0, [=](void *) { return FPDF_LoadDocument(path, password); });
}

int xn_pdf_count(void *handle) {
    return FPDF_GetPageCount(static_cast<Document *>(handle)->pdf);
}

int xn_pdf_size(void *handle, int index, double *width, double *height) {
    FS_SIZEF size{};
    if (!FPDF_GetPageSizeByIndexF(static_cast<Document *>(handle)->pdf, index, &size)) return 0;
    *width = size.width;
    *height = size.height;
    return 1;
}

int xn_pdf_render(void *handle, int index, int width, int height, int32_t *pixels) {
    return xn_pdf_render_region(handle, index, 0, width, height, 0, 0, width, height, pixels);
}

int xn_pdf_render_region(void *handle, int index, int turn, int full_width, int full_height,
                         int left, int top, int width, int height, int32_t *pixels) {
    if (!pixels || width <= 0 || height <= 0 || width > INT_MAX / 4 / height ||
        full_width < width || full_height < height || left < 0 || top < 0 ||
        left > full_width - width || top > full_height - height) return 0;
    FPDF_PAGE page = GetPage(static_cast<Document *>(handle), index);
    if (!page) return 0;
    FPDF_BITMAP bitmap = FPDFBitmap_CreateEx(width, height, FPDFBitmap_BGRA, pixels, width * 4);
    const bool ready = bitmap && FPDFBitmap_FillRect(bitmap, 0, 0, width, height, 0xffffffff);
    if (ready) FPDF_RenderPageBitmap(bitmap, page, -left, -top, full_width, full_height, turn & 3, FPDF_ANNOT);
    if (bitmap) FPDFBitmap_Destroy(bitmap);
    return ready;
}

int xn_pdf_is_cached(void *handle, int index) {
    return CachedPage(static_cast<Document *>(handle), index) != nullptr;
}

void xn_pdf_text(void *handle, int index, int turn, int geometry, void *context, xn_pdf_text_visitor visit) {
    auto *doc = static_cast<Document *>(handle);
    FPDF_PAGE page = geometry ? GetPage(doc, index) : CachedPage(doc, index);
    // A book-wide search neither evicts visible pages nor changes their LRU order.
    std::unique_ptr<std::remove_pointer_t<FPDF_PAGE>, decltype(&FPDF_ClosePage)> temporary(nullptr, FPDF_ClosePage);
    if (!geometry && !page) {
        temporary.reset(FPDF_LoadPage(doc->pdf, index));
        page = temporary.get();
    }
    if (!page) return;
    std::unique_ptr<std::remove_pointer_t<FPDF_TEXTPAGE>, decltype(&FPDFText_ClosePage)> text(LoadTextPage(page), FPDFText_ClosePage);
    if (!text) return;
    CharReader reader(text.get());
    const int count = reader.count();
    if (geometry && count > INT_MAX / 4) return;
    std::vector<int32_t> codes(count);
    std::vector<int8_t> flags(count);
    std::vector<float> boxes(geometry ? 4 * count : 0);
    std::vector<float> angles(geometry ? count : 0);
    const DisplayMap map = geometry ? MapFor(page, turn & 3) : DisplayMap{};
    float angle = 0;
    bool turned = false;
    for (int i = 0; i < count; ++i) {
        reader.Read(i, &codes[i], &flags[i]);
        if (!geometry) continue;
        FS_RECTF rect{};
        FPDFText_GetLooseCharBox(text.get(), i, &rect);
        const float xs[] = {rect.left, rect.right};
        const float ys[] = {rect.bottom, rect.top};
        const auto box = Box(map, xs, ys, 2);
        std::copy(box.begin(), box.end(), boxes.begin() + 4 * i);
        FS_MATRIX m;
        if (!(flags[i] & kTextGenerated) && FPDFText_GetMatrix(text.get(), i, &m)) angle = DisplayAngle(map, m);
        angles[i] = angle;
        turned |= angle != 0;
    }
    visit(context, count, codes.data(), flags.data(), geometry ? boxes.data() : nullptr, turned ? angles.data() : nullptr);
}

void xn_pdf_image_rects(void *handle, int index, int turn, void *context, xn_pdf_rects_visitor visit) {
    turn &= 3;
    FPDF_PAGE page = GetPage(static_cast<Document *>(handle), index);
    if (!page) return;
    const DisplayMap map = MapFor(page, turn);
    const bool across = turn % 2 == 1;
    const float w = across ? FPDF_GetPageHeightF(page) : FPDF_GetPageWidthF(page);
    const float h = across ? FPDF_GetPageWidthF(page) : FPDF_GetPageHeightF(page);
    std::vector<float> rects;
    const int count = FPDFPage_CountObjects(page);
    for (int i = 0; i < count; ++i) {
        AddImages(FPDFPage_GetObject(page, i), {1, 0, 0, 1, 0, 0}, map, w, h, &rects);
    }
    if (rects.size() <= INT_MAX) visit(context, rects.data(), static_cast<int>(rects.size()));
}

void xn_pdf_links(void *handle, int index, int turn, void *context, xn_pdf_link_visitor visit) {
    auto *doc = static_cast<Document *>(handle);
    FPDF_PAGE page = GetPage(doc, index);
    if (!page) return;
    const DisplayMap map = MapFor(page, turn & 3);
    int pos = 0;
    FPDF_LINK link;
    while (FPDFLink_Enumerate(page, &pos, &link)) {
        int dest = -1;
        std::string uri;
        if (FPDF_DEST d = FPDFLink_GetDest(doc->pdf, link)) {
            dest = FPDFDest_GetDestPageIndex(doc->pdf, d);
        } else if (FPDF_ACTION action = FPDFLink_GetAction(link)) {
            const unsigned long type = FPDFAction_GetType(action);
            if (type == PDFACTION_GOTO) {
                if (FPDF_DEST ad = FPDFAction_GetDest(doc->pdf, action)) {
                    dest = FPDFDest_GetDestPageIndex(doc->pdf, ad);
                }
            } else if (type == PDFACTION_URI) {
                // The length includes the terminating NUL.
                const unsigned long n = FPDFAction_GetURIPath(doc->pdf, action, nullptr, 0);
                if (n > 1) {
                    uri.resize(n);
                    FPDFAction_GetURIPath(doc->pdf, action, uri.data(), n);
                    uri.resize(n - 1);
                }
            }
        }
        if (dest < 0 && uri.empty()) continue;
        bool emitted = false;
        const int quads = FPDFLink_CountQuadPoints(link);
        for (int q = 0; q < quads; ++q) {
            FS_QUADPOINTSF p;
            if (!FPDFLink_GetQuadPoints(link, q, &p)) continue;
            const float xs[] = {p.x1, p.x2, p.x3, p.x4};
            const float ys[] = {p.y1, p.y2, p.y3, p.y4};
            visit(context, Box(map, xs, ys, 4).data(), dest, uri.data(), uri.size());
            emitted = true;
        }
        FS_RECTF rect;
        if (!emitted && FPDFLink_GetAnnotRect(link, &rect)) {
            const float xs[] = {rect.left, rect.right};
            const float ys[] = {rect.bottom, rect.top};
            visit(context, Box(map, xs, ys, 2).data(), dest, uri.data(), uri.size());
        }
    }
}

void xn_pdf_outline(void *handle, int limit, void *context, xn_pdf_bookmark_visitor visit) {
    if (limit <= 0) return;
    auto pdf = static_cast<Document *>(handle)->pdf;
    std::vector<std::pair<FPDF_BOOKMARK, int>> stack{{FPDFBookmark_GetFirstChild(pdf, nullptr), 0}};
    std::set<FPDF_BOOKMARK> seen;
    while (!stack.empty() && seen.size() < static_cast<size_t>(limit)) {
        const auto [bookmark, level] = stack.back();
        stack.pop_back();
        if (!bookmark || !seen.insert(bookmark).second) continue;
        const auto bytes = FPDFBookmark_GetTitle(bookmark, nullptr, 0);
        std::vector<uint16_t> title(bytes / 2);
        if (!title.empty()) FPDFBookmark_GetTitle(bookmark, title.data(), bytes);
        visit(context, title.data(), title.empty() ? 0 : title.size() - 1, BookmarkPage(pdf, bookmark), level);
        stack.emplace_back(FPDFBookmark_GetNextSibling(pdf, bookmark), level);
        if (level < 64) stack.emplace_back(FPDFBookmark_GetFirstChild(pdf, bookmark), level + 1);
    }
}

void xn_pdf_close(void *handle) {
    auto *doc = static_cast<Document *>(handle);
    for (const auto &entry : doc->pages) FPDF_ClosePage(entry.second);
    FPDF_CloseDocument(doc->pdf);
    doc->~Document();
    std::free(doc);
}
