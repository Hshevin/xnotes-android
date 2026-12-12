use docxide_pdf::{Compression, ConvertOptions};
use std::{
    fs::File,
    io::{Read, Write},
    os::fd::FromRawFd,
};

fn options(fonts: &str) -> ConvertOptions {
    ConvertOptions::new()
        .system_fonts(false)
        .font_dirs([fonts].into_iter().filter(|name| !name.is_empty()))
        .font(include_bytes!(concat!(env!("DOCX_FONTS"), "/LiberationSerif-Bold.ttf")).to_vec())
        .font(
            include_bytes!(concat!(
                env!("DOCX_FONTS"),
                "/LiberationSerif-BoldItalic.ttf"
            ))
            .to_vec(),
        )
        .font(include_bytes!(concat!(env!("DOCX_FONTS"), "/LiberationSerif-Italic.ttf")).to_vec())
        .font(include_bytes!(concat!(env!("DOCX_FONTS"), "/LiberationSerif-Regular.ttf")).to_vec())
        .font(include_bytes!(concat!(env!("DOCX_FONTS"), "/NotoSerifCJKsc-Regular.otf")).to_vec())
        .font_cache(false)
        .compression(Compression::Fast)
}

fn render(input: &[u8], fonts: &str) -> Option<Vec<u8>> {
    Some(docxide_pdf::convert(input, &options(fonts)).ok()?.pdf)
}

// iPadOS converts inside the application process. Reject oversized archives before
// building the display list, using the same in-memory snapshot for layout.
#[cfg(target_os = "ios")]
fn render_ios(bytes: Vec<u8>) -> Option<Vec<u8>> {
    let archive = zip::ZipArchive::new(std::io::Cursor::new(&bytes)).ok()?;
    if archive.decompressed_size()? > 512 * 1024 * 1024 {
        return None;
    }
    render(&bytes, "")
}

// The service transfers ownership of both descriptors, including on failure.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn xnotes_convert(input: i32, output: i32) -> bool {
    std::panic::catch_unwind(|| {
        let mut source = unsafe { File::from_raw_fd(input) };
        let mut dest = unsafe { File::from_raw_fd(output) };
        let mut bytes = Vec::new();
        #[cfg(target_os = "ios")]
        {
            const LIMIT: u64 = 128 * 1024 * 1024;
            if source.metadata().ok()?.len() > LIMIT {
                return None;
            }
            (&mut source).take(LIMIT + 1).read_to_end(&mut bytes).ok()?;
            if bytes.len() as u64 > LIMIT {
                return None;
            }
        }
        #[cfg(not(target_os = "ios"))]
        source.read_to_end(&mut bytes).ok()?;
        #[cfg(not(target_os = "ios"))]
        let pdf = render(&bytes, "/system/fonts")?;
        // The iPad worker's default stack is too small for deeply nested layout.
        // Use the bundled faces only and join before returning the output file.
        #[cfg(target_os = "ios")]
        let pdf = std::thread::Builder::new()
            .stack_size(8 * 1024 * 1024)
            .spawn(move || render_ios(bytes))
            .ok()?
            .join()
            .ok()??;
        dest.write_all(&pdf).ok()
    })
    .ok()
    .flatten()
    .is_some()
}

#[cfg(test)]
mod tests {
    use super::*;
    use docxide_pdf::display::{Document, Item};

    fn text_by_face(doc: &Document, items: &[Item], family: &str, text: &mut String) {
        for item in items {
            match item {
                Item::Group(items) => text_by_face(doc, items, family, text),
                Item::Text(run) if doc.fonts[run.font].name.contains(family) => {
                    for glyph in &run.glyphs {
                        text.push_str(&glyph.text);
                    }
                }
                _ => {}
            }
        }
    }

    #[test]
    fn mixed_script_without_system_fonts() {
        let input = include_bytes!(concat!(
            env!("DOCX_FONTS"),
            "/../../../../androidTest/assets/mixed.docx"
        ));
        let result = docxide_pdf::convert(input, &options("/no-fonts").display_list(true)).unwrap();
        assert!(result.pdf.starts_with(b"%PDF-"));
        let doc = result.display.unwrap();
        assert_eq!(doc.pages.len(), 2);
        assert_eq!(doc.images.len(), 1);
        for (page, font, expected) in [
            (0, "NotoSerifCJK", "中文排版测试"),
            (0, "LiberationSerif", "Missing"),
            (1, "NotoSerifCJK", "第二页"),
        ] {
            let mut text = String::new();
            text_by_face(&doc, &doc.pages[page].items, font, &mut text);
            assert!(
                text.contains(expected),
                "expected {expected} in {font}, got {text}"
            );
        }
    }

    #[test]
    fn invalid_archive_is_rejected() {
        assert!(render(b"invalid", "/no-fonts").is_none());
    }
}
