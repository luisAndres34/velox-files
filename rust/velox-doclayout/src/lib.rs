//! `velox-doclayout`: Unified pure-Rust `vello_cpu` + `usvg` vector Display List,
//! binary sniffer + anti-Zip Bomb OPC container, MS-OFFCRYPTO OOXML decryption,
//! metric-equivalent SIL OFL font store, DOCX paginated/reflow engine, and PPTX engine.

pub mod container;
pub mod display;
pub mod docx_engine;
pub mod fonts;
pub mod pptx_engine;

pub use container::{
    decrypt_ooxml_to_mapped, is_encrypted_ooxml, sniff_bytes, sniff_fd, sniff_path, DecryptError,
    SafeMappedFile, SniffedKind,
};
pub use display::{DisplayDocument, DisplayPage, DrawOp, OfficeSearchHit, PageTextMap};
pub use docx_engine::{open_docx_bytes, open_docx_fd, open_docx_path, DocOpenError};
pub use pptx_engine::{open_pptx_bytes, open_pptx_fd, open_pptx_path};

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Cursor, Write};

    fn build_zip(entries: &[(&str, &[u8])]) -> Vec<u8> {
        let mut cur = Cursor::new(Vec::new());
        {
            let mut zw = zip::ZipWriter::new(&mut cur);
            let opts = zip::write::SimpleFileOptions::default()
                .compression_method(zip::CompressionMethod::Deflated);
            for (name, data) in entries {
                zw.start_file(*name, opts).unwrap();
                zw.write_all(data).unwrap();
            }
            zw.finish().unwrap();
        }
        cur.into_inner()
    }

    fn build_minimal_docx() -> Vec<u8> {
        let content_types = br#"<?xml version="1.0" encoding="UTF-8"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>"#;
        let rels = br#"<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"#;
        let doc_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:body>
    <w:p>
      <w:pPr><w:pStyle w:val="Heading1"/></w:pPr>
      <w:r><w:t>Informe Técnico de Velox</w:t></w:r>
    </w:p>
    <w:p>
      <w:r><w:t>Evaluación completa de rendimiento y búsqueda geométrica.</w:t></w:r>
    </w:p>
    <w:tbl>
      <w:tr>
        <w:tc><w:p><w:r><w:t>Módulo</w:t></w:r></w:p></w:tc>
        <w:tc><w:p><w:r><w:t>Estado</w:t></w:r></w:p></w:tc>
      </w:tr>
      <w:tr>
        <w:tc><w:p><w:r><w:t>Motor DOCX</w:t></w:r></w:p></w:tc>
        <w:tc><w:p><w:r><w:t>Listo</w:t></w:r></w:p></w:tc>
      </w:tr>
    </w:tbl>
    <w:sectPr>
      <w:pgSz w:w="12240" w:h="15840"/>
      <w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/>
    </w:sectPr>
  </w:body>
</w:document>"#.as_bytes();

        build_zip(&[
            ("[Content_Types].xml", content_types),
            ("_rels/.rels", rels),
            ("word/document.xml", doc_xml),
        ])
    }

    fn build_minimal_pptx_with_table_and_notes() -> Vec<u8> {
        let content_types = br#"<?xml version="1.0" encoding="UTF-8"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/>
  <Override PartName="/ppt/slides/slide1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>
  <Override PartName="/ppt/notesSlides/notesSlide1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.notesSlide+xml"/>
</Types>"#;
        let rels = br#"<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="ppt/presentation.xml"/>
</Relationships>"#;
        let pres_xml = br#"<?xml version="1.0" encoding="UTF-8"?>
<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <p:sldIdLst><p:sldId id="256" r:id="rId1"/></p:sldIdLst>
  <p:sldSz cx="12192000" cy="6858000"/>
</p:presentation>"#;
        let pres_rels = br#"<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
</Relationships>"#;
        let slide1_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
<p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
       xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
  <p:cSld>
    <p:spTree>
      <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
      <p:grpSpPr/>
      <p:sp>
        <p:nvSpPr><p:cNvPr id="2" name="Title 1"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>
        <p:spPr>
          <a:xfrm><a:off x="609600" y="381000"/><a:ext cx="10972800" cy="1143000"/></a:xfrm>
          <a:prstGeom prst="rect"><a:avLst/></a:prstGeom>
        </p:spPr>
        <p:txBody>
          <a:bodyPr/>
          <a:p><a:r><a:rPr sz="3200" b="1"/><a:t>Presentación Ejecutiva Q4</a:t></a:r></a:p>
        </p:txBody>
      </p:sp>
      <p:graphicFrame>
        <p:nvGraphicFramePr><p:cNvPr id="3" name="Table 1"/><p:cNvGraphicFramePr/><p:nvPr/></p:nvGraphicFramePr>
        <p:xfrm><a:off x="609600" y="1905000"/><a:ext cx="9144000" cy="2286000"/></p:xfrm>
        <a:graphic>
          <a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/table">
            <a:tbl>
              <a:tblPr firstRow="1" bandRow="1"/>
              <a:tblGrid><a:gridCol w="4572000"/><a:gridCol w="4572000"/></a:tblGrid>
              <a:tr h="762000">
                <a:tc><a:txBody><a:bodyPr/><a:p><a:r><a:t>Región</a:t></a:r></a:p></a:txBody></a:tc>
                <a:tc><a:txBody><a:bodyPr/><a:p><a:r><a:t>Ingresos</a:t></a:r></a:p></a:txBody></a:tc>
              </a:tr>
              <a:tr h="762000">
                <a:tc><a:txBody><a:bodyPr/><a:p><a:r><a:t>LatAm</a:t></a:r></a:p></a:txBody></a:tc>
                <a:tc><a:txBody><a:bodyPr/><a:p><a:r><a:t>450K</a:t></a:r></a:p></a:txBody></a:tc>
              </a:tr>
            </a:tbl>
          </a:graphicData>
        </a:graphic>
      </p:graphicFrame>
    </p:spTree>
  </p:cSld>
</p:sld>"#.as_bytes();
        let slide1_rels = br#"<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide" Target="../notesSlides/notesSlide1.xml"/>
</Relationships>"#;
        let notes1_xml = br#"<?xml version="1.0" encoding="UTF-8"?>
<p:notes xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
         xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
  <p:cSld>
    <p:spTree>
      <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
      <p:grpSpPr/>
      <p:sp>
        <p:nvSpPr><p:cNvPr id="2" name="Notes"/><p:cNvSpPr/><p:nvPr><p:ph type="body" idx="1"/></p:nvPr></p:nvSpPr>
        <p:spPr/>
        <p:txBody>
          <a:bodyPr/>
          <a:p><a:r><a:t>Recordar mencionar crecimiento interanual confidencial.</a:t></a:r></a:p>
        </p:txBody>
      </p:sp>
    </p:spTree>
  </p:cSld>
</p:notes>"#;

        build_zip(&[
            ("[Content_Types].xml", content_types),
            ("_rels/.rels", rels),
            ("ppt/presentation.xml", pres_xml),
            ("ppt/_rels/presentation.xml.rels", pres_rels),
            ("ppt/slides/slide1.xml", slide1_xml),
            ("ppt/slides/_rels/slide1.xml.rels", slide1_rels),
            ("ppt/notesSlides/notesSlide1.xml", notes1_xml),
        ])
    }

    #[test]
    fn sniff_and_security_path_traversal_rejection() {
        assert_eq!(sniff_bytes(b"%PDF-1.7\n", "doc.bin"), SniffedKind::Pdf);
        assert_eq!(sniff_bytes(b"a,b,c\n1,2,3\n", "data.csv"), SniffedKind::SheetCsv);

        // Malicious ZIP with path traversal (`../evil.xml`) must be safely rejected (not parsed as DOCX!)
        let malicious = build_zip(&[
            ("../evil.xml", b"boom"),
            ("word/document.xml", b"<w:document/>"),
        ]);
        assert_eq!(sniff_bytes(&malicious, "bad.zip"), SniffedKind::Unknown);
        assert!(open_docx_bytes(&malicious, None, 0.0, None).is_err());
    }

    #[test]
    fn docx_pagination_reflow_search_and_vello_raster() {
        let bytes = build_minimal_docx();
        assert_eq!(sniff_bytes(&bytes, "unknown.bin"), SniffedKind::WordDocx);

        // Standard paginated mode
        let doc = open_docx_bytes(&bytes, None, 0.0, None).unwrap();
        assert_eq!(doc.page_count(), 1);
        assert!((doc.pages[0].width_pt - 612.0).abs() < 2.0);

        // Accent-insensitive geometric search finds "Técnico" with query "tecnico" AND table text "Motor DOCX"
        let hits = doc.search_sync("tecnico", false, false);
        assert_eq!(hits.len(), 1);
        assert!(!hits[0].rects.is_empty());
        let tbl_hits = doc.search_sync("motor docx", false, false);
        assert_eq!(tbl_hits.len(), 1);

        // Mobile reflow mode produces narrower page width
        let mobile = open_docx_bytes(&bytes, None, 360.0, None).unwrap();
        assert!((mobile.pages[0].width_pt - 360.0).abs() < 1.0);

        // Unified vello_cpu rasterization succeeds with non-white ink pixels
        let pixmap = doc.render_full_page(0, 306, 396).unwrap();
        let rgba = pixmap.data_as_u8_slice();
        assert_eq!(rgba.len(), 306 * 396 * 4);
        assert!(rgba.chunks_exact(4).any(|p| p[0] < 240 || p[1] < 240 || p[2] < 240));
    }

    #[test]
    fn pptx_table_notes_search_and_vello_raster() {
        let bytes = build_minimal_pptx_with_table_and_notes();
        assert_eq!(sniff_bytes(&bytes, "unknown.bin"), SniffedKind::SlidePptx);

        let doc = open_pptx_bytes(&bytes, None, None).unwrap();
        assert_eq!(doc.page_count(), 1);
        assert!((doc.pages[0].width_pt - 960.0).abs() < 2.0);
        assert!((doc.pages[0].height_pt - 540.0).abs() < 2.0);
        assert!(doc.slide_notes(0).contains("interanual"));

        // Accent-insensitive search finds title ("Presentación"), table cell ("Región"), AND speaker note ("confidencial")
        assert_eq!(doc.search_sync("presentacion", false, false).len(), 1);
        assert_eq!(doc.search_sync("region", false, false).len(), 1);
        let note_hits = doc.search_sync("confidencial", false, false);
        assert_eq!(note_hits.len(), 1);
        assert!(note_hits[0].in_notes);

        // Unified vello_cpu rasterization renders slide & table
        let pixmap = doc.render_full_page(0, 480, 270).unwrap();
        let rgba = pixmap.data_as_u8_slice();
        assert_eq!(rgba.len(), 480 * 270 * 4);
        assert!(rgba.chunks_exact(4).any(|p| p[0] < 240 || p[1] < 240 || p[2] < 240));
    }

    fn build_fake_agile_cfb(spin_count: u32, declared_total_size: u64) -> Vec<u8> {
        let mut cur = Cursor::new(Vec::new());
        {
            let mut comp = cfb::CompoundFile::create(&mut cur).unwrap();
            let xml = format!(
                r#"<?xml version="1.0" encoding="UTF-8"?>
<encryption xmlns="http://schemas.microsoft.com/office/2006/encryption"
            xmlns:p="http://schemas.microsoft.com/office/2006/keyEncryptor/password">
  <keyData saltSize="16" blockSize="16" keyBits="256" hashSize="64"
           cipherAlgorithm="AES" cipherChaining="ChainingModeCBC"
           hashAlgorithm="SHA512" saltValue="AAAAAAAAAAAAAAAAAAAAAA=="/>
  <keyEncryptors>
    <keyEncryptor uri="http://schemas.microsoft.com/office/2006/keyEncryptor/password">
      <p:encryptedKey spinCount="{spin_count}" saltSize="16" blockSize="16" keyBits="256"
                      hashSize="64" cipherAlgorithm="AES" cipherChaining="ChainingModeCBC"
                      hashAlgorithm="SHA512" saltValue="AAAAAAAAAAAAAAAAAAAAAA=="
                      encryptedVerifierHashInput="AAAAAAAAAAAAAAAAAAAAAA=="
                      encryptedVerifierHashValue="AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
                      encryptedKeyValue="AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="/>
    </keyEncryptor>
  </keyEncryptors>
</encryption>"#
            );
            let mut ei = comp.create_stream("/EncryptionInfo").unwrap();
            ei.write_all(&4u16.to_le_bytes()).unwrap();
            ei.write_all(&4u16.to_le_bytes()).unwrap();
            ei.write_all(&0u32.to_le_bytes()).unwrap();
            ei.write_all(xml.as_bytes()).unwrap();

            let mut ep = comp.create_stream("/EncryptedPackage").unwrap();
            ep.write_all(&declared_total_size.to_le_bytes()).unwrap();
            ep.write_all(&[0u8; 64]).unwrap();
        }
        cur.into_inner()
    }

    #[test]
    fn ooxml_spincount_dos_and_oversize_rejected_instantly() {
        let t0 = std::time::Instant::now();
        let huge_spin = build_fake_agile_cfb(u32::MAX, 32);
        assert!(is_encrypted_ooxml(&huge_spin));
        let res = decrypt_ooxml_to_mapped(&huge_spin, "pw", None);
        assert!(matches!(res, Err(DecryptError::Unsupported(_))));
        assert!(t0.elapsed().as_secs() < 2, "spinCount DoS guard must fail immediately");

        let huge_size = build_fake_agile_cfb(1000, 100 * 1024 * 1024 * 1024);
        let res2 = decrypt_ooxml_to_mapped(&huge_size, "pw", None);
        assert!(res2.is_err());
    }

    #[test]
    fn svg_group_transform_and_office_search_gen_isolation() {
        // 1. SVG <g transform="translate(120, 40)"> must shift <text> ink into x >= 115
        let svg = r##"<svg xmlns="http://www.w3.org/2000/svg" width="240" height="100">
          <g transform="translate(120, 40)">
            <text x="0" y="16" font-size="16" fill="#000000">Velox</text>
          </g>
        </svg>"##;
        let page = DisplayPage {
            width_pt: 240.0,
            height_pt: 100.0,
            y_offset_pt: 0.0,
            bg_argb: 0xFFFF_FFFF,
            ops: vec![DrawOp::Svg {
                x: 0.0,
                y: 0.0,
                w: 240.0,
                h: 100.0,
                parsed: crate::display::parse_svg_once(svg).map(std::sync::Arc::new),
            }],
            text_map: PageTextMap::default(),
            notes: String::new(),
        };
        let doc = DisplayDocument::from_pages(vec![page], 12.0);
        let pixmap = doc.render_full_page(0, 240, 100).unwrap();
        let rgba = pixmap.data_as_u8_slice();
        let mut dark_right = 0usize;
        let mut dark_left = 0usize;
        for y in 0..100usize {
            for x in 0..240usize {
                let off = (y * 240 + x) * 4;
                if rgba[off] < 200 && rgba[off + 1] < 200 && rgba[off + 2] < 200 {
                    if x >= 110 {
                        dark_right += 1;
                    } else if x < 80 {
                        dark_left += 1;
                    }
                }
            }
        }
        assert!(dark_right > 15, "Expected translated SVG text ink on right half, got {dark_right}");
        assert_eq!(dark_left, 0, "Untranslated origin should have zero ink, got {dark_left}");

        // 2. Generation token isolation on DisplayDocument search
        let docx = open_docx_bytes(&build_minimal_docx(), None, 0.0, None).unwrap();
        let gen1 = docx.start_search_async("tecnico", false, false);
        let gen2 = docx.start_search_async("motor", false, false);
        assert!(gen2 > gen1);
        // Wait for gen2 to finish
        for _ in 0..50 {
            if docx.search_status(gen2)[3] == 1 {
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(5));
        }
        assert_eq!(docx.search_status(gen2)[0], 1);
        // Stale gen1 must report 0 hits & None focus
        assert_eq!(docx.search_status(gen1)[0], 0);
        assert!(docx.search_hit_focus(gen1, 0).is_none());
    }

    #[test]
    fn docx_realistic_units_margins_fonts_table_border_and_footer_page_field() {
        assert!((docx_engine::half_points_to_pt(22.0) - 11.0).abs() < 0.01);
        assert!((docx_engine::half_points_to_pt(48.0) - 24.0).abs() < 0.01);
        assert!((docx_engine::twips_to_pt(1440.0) - 72.0).abs() < 0.01);

        let content_types = br#"<?xml version="1.0" encoding="UTF-8"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
  <Override PartName="/word/footer1.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.footer+xml"/>
</Types>"#;
        let rels = br#"<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"#;
        let doc_rels = br#"<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rIdFooter1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/footer" Target="footer1.xml"/>
</Relationships>"#;
        let footer1 = r#"<?xml version="1.0" encoding="UTF-8"?>
<w:ftr xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:p>
    <w:pPr><w:jc w:val="right"/></w:pPr>
    <w:r><w:t xml:space="preserve">Material de apoyo para el equipo • </w:t></w:r>
    <w:fldSimple w:instr=" PAGE "><w:r><w:t>1</w:t></w:r></w:fldSimple>
  </w:p>
</w:ftr>"#
            .as_bytes();

        let mut rows_xml = String::new();
        for i in 1..=6 {
            rows_xml.push_str(&format!(
                r#"<w:tr>
                  <w:tc><w:p><w:r><w:rPr><w:sz w:val="22"/></w:rPr><w:t>Integrante {i}</w:t></w:r></w:p></w:tc>
                  <w:tc><w:p><w:r><w:rPr><w:sz w:val="22"/></w:rPr><w:t>Explicación detallada del protocolo ICMP fase {i}.</w:t></w:r></w:p></w:tc>
                </w:tr>"#
            ));
        }

        let doc_xml = format!(
            r#"<?xml version="1.0" encoding="UTF-8"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <w:body>
    <w:p>
      <w:pPr>
        <w:spacing w:before="240" w:after="160"/>
        <w:pBdr><w:bottom w:val="single" w:sz="12" w:space="4" w:color="1F3864"/></w:pBdr>
      </w:pPr>
      <w:r><w:rPr><w:b/><w:sz w:val="48"/></w:rPr><w:t>ICMP</w:t></w:r>
    </w:p>
    <w:p>
      <w:pPr><w:spacing w:before="120" w:after="160"/></w:pPr>
      <w:r><w:rPr><w:sz w:val="22"/></w:rPr><w:t>Equipo de 6 integrantes • Duración estimada: 10 a 15 minutos.</w:t></w:r>
    </w:p>
    <w:tbl>
      <w:tblGrid><w:gridCol w:w="3000"/><w:gridCol w:w="6360"/></w:tblGrid>
      {rows_xml}
    </w:tbl>
    <w:sectPr>
      <w:footerReference w:type="default" r:id="rIdFooter1"/>
      <w:pgSz w:w="12240" w:h="15840"/>
      <w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/>
    </w:sectPr>
  </w:body>
</w:document>"#
        );

        let zip = build_zip(&[
            ("[Content_Types].xml", content_types),
            ("_rels/.rels", rels),
            ("word/_rels/document.xml.rels", doc_rels),
            ("word/document.xml", doc_xml.as_bytes()),
            ("word/footer1.xml", footer1),
        ]);

        let doc = open_docx_bytes(&zip, None, 0.0, None).unwrap();
        assert!(doc.page_count() <= 2, "Expected <= 2 pages, got {}", doc.page_count());
        assert_eq!(doc.page_count(), 1);
        assert!((doc.pages[0].width_pt - 612.0).abs() < 0.5);
        assert!((doc.pages[0].height_pt - 792.0).abs() < 0.5);

        let mut saw_24pt_title = false;
        let mut saw_11pt_body = false;
        let mut saw_margin_72 = false;
        let mut saw_bottom_border = false;
        let mut saw_footer_page_1 = false;

        for op in &doc.pages[0].ops {
            match op {
                DrawOp::TextRun { x, text, font_size_pt, .. } => {
                    if text.contains("ICMP") && (*font_size_pt - 24.0).abs() < 0.1 {
                        saw_24pt_title = true;
                        if (*x - 72.0).abs() < 0.5 {
                            saw_margin_72 = true;
                        }
                    }
                    if text.contains("Equipo de 6") && (*font_size_pt - 11.0).abs() < 0.1 {
                        saw_11pt_body = true;
                    }
                    if text.contains("Material de apoyo") && text.contains("1") {
                        saw_footer_page_1 = true;
                    }
                }
                DrawOp::Line { argb, .. } => {
                    if *argb == 0xFF1F3864 {
                        saw_bottom_border = true;
                    }
                }
                _ => {}
            }
        }
        assert!(saw_24pt_title, "Title w:sz=48 must resolve to 24.0 pt");
        assert!(saw_margin_72, "Margin w:left=1440 twips must resolve to 72.0 pt");
        assert!(saw_11pt_body, "Body w:sz=22 must resolve to 11.0 pt");
        assert!(saw_bottom_border, "Paragraph w:pBdr bottom rule must render");
        assert!(saw_footer_page_1, "Footer PAGE field must evaluate to page number 1");

        // Mobile reflow mode must also remain compact (<= 2 pages)
        let mobile = open_docx_bytes(&zip, None, 412.0, None).unwrap();
        assert!(
            mobile.page_count() <= 2,
            "Mobile reflow expected <= 2 pages, got {}",
            mobile.page_count()
        );
    }

    #[test]
    fn svg_tspan_multiline_renders_distinct_rows() {
        let svg = r##"<svg xmlns="http://www.w3.org/2000/svg" width="200" height="100">
          <text x="10" y="20" font-size="14" fill="#000000">
            <tspan x="10" dy="0">Upper</tspan>
            <tspan x="10" dy="40">Lower</tspan>
          </text>
        </svg>"##;
        let page = DisplayPage {
            width_pt: 200.0,
            height_pt: 100.0,
            y_offset_pt: 0.0,
            bg_argb: 0xFFFF_FFFF,
            ops: vec![DrawOp::Svg {
                x: 0.0,
                y: 0.0,
                w: 200.0,
                h: 100.0,
                parsed: crate::display::parse_svg_once(svg).map(std::sync::Arc::new),
            }],
            text_map: PageTextMap::default(),
            notes: String::new(),
        };
        let doc = DisplayDocument::from_pages(vec![page], 12.0);
        let pixmap = doc.render_full_page(0, 200, 100).unwrap();
        let rgba = pixmap.data_as_u8_slice();
        let mut upper_ink = 0usize;
        let mut lower_ink = 0usize;
        for y in 0..100usize {
            for x in 0..200usize {
                let off = (y * 200 + x) * 4;
                if rgba[off] < 200 && rgba[off + 1] < 200 && rgba[off + 2] < 200 {
                    if y < 30 {
                        upper_ink += 1;
                    } else if y > 40 {
                        lower_ink += 1;
                    }
                }
            }
        }
        assert!(upper_ink > 10, "Expected upper tspan ink, got {upper_ink}");
        assert!(lower_ink > 10, "Expected lower tspan ink, got {lower_ink}");
    }

    #[test]
    fn decoded_image_cache_evicts_lru_within_budget() {
        let cache = crate::display::DecodedImageCache::new(1024 * 1024); // 1 MiB minimum budget
        let pm1 = std::sync::Arc::new(vello_cpu::Pixmap::new(400, 400)); // ~640 KB
        let pm2 = std::sync::Arc::new(vello_cpu::Pixmap::new(400, 400)); // ~640 KB
        cache.put(1, pm1);
        assert_eq!(cache.len(), 1);
        cache.put(2, pm2);
        // Inserting pm2 must evict pm1 so total stays within 1 MiB budget
        assert_eq!(cache.len(), 1);
        assert!(cache.get(1).is_none());
        assert!(cache.get(2).is_some());
    }
}
