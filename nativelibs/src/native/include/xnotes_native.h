#pragma once
#include <stdint.h>
#include <stdbool.h>
#include <os/proc.h>

static inline uint64_t xn_available_memory(void) { return os_proc_available_memory(); }

#ifdef __cplusplus
extern "C" {
#endif

// The converter takes ownership of both open file descriptors, even on failure.
bool xnotes_convert(int input, int output);

void *xn_pdf_open(const void *bytes, int length, const char *password);
void *xn_pdf_open_file(const char *path, const char *password);
int xn_pdf_count(void *handle);
int xn_pdf_size(void *handle, int index, double *width, double *height);
int xn_pdf_render(void *handle, int index, int width, int height, int32_t *pixels);
int xn_pdf_render_region(void *handle, int index, int turn, int full_width, int full_height,
                         int left, int top, int width, int height, int32_t *pixels);
int xn_pdf_is_cached(void *handle, int index);
// Visitors run synchronously. All pointer arguments are borrowed for the duration of the call.
typedef void (*xn_pdf_text_visitor)(void *context, int count, const int32_t *codes, const int8_t *flags,
                                    const float *boxes, const float *angles);
void xn_pdf_text(void *handle, int index, int turn, int geometry, void *context, xn_pdf_text_visitor visit);
typedef void (*xn_pdf_rects_visitor)(void *context, const float *rects, int length);
void xn_pdf_image_rects(void *handle, int index, int turn, void *context, xn_pdf_rects_visitor visit);
typedef void (*xn_pdf_link_visitor)(void *context, const float *box, int dest, const char *uri, int uri_size);
void xn_pdf_links(void *handle, int index, int turn, void *context, xn_pdf_link_visitor visit);
typedef void (*xn_pdf_bookmark_visitor)(void *context, const uint16_t *title, int length, int page, int level);
void xn_pdf_outline(void *handle, int limit, void *context, xn_pdf_bookmark_visitor visit);
void xn_pdf_close(void *handle);

int xn_ts_count(void);
const char *xn_ts_name(int index);
char *xn_ts_parse(int index, const void *bytes, int length);
// Successful results are owned by the caller. count is the number of int32 values.
int32_t *xn_ts_highlight(int index, const void *text, int length, const void *scm, int size, int *count);
typedef void (*xn_ts_name_visitor)(void *context, const char *name, int length);
bool xn_ts_capture_names(int index, const void *scm, int size, void *context, xn_ts_name_visitor visit);
void xn_ts_free(void *result);

#ifdef __cplusplus
}
#endif
