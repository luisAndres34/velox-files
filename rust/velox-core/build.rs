fn main() {
    let target_os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    if target_os == "android" {
        // Mandatory for Android 15+ (16 KB memory page alignment for ELF LOAD segments)
        println!("cargo:rustc-link-arg=-Wl,-z,max-page-size=16384");
        println!("cargo:rustc-link-arg=-Wl,-z,common-page-size=16384");
        // Link Android NDK system libraries for AHardwareBuffer & AImageDecoder
        println!("cargo:rustc-link-lib=android");
        println!("cargo:rustc-link-lib=jnigraphics");
        println!("cargo:rustc-link-lib=log");
    }
    println!("cargo:rerun-if-changed=build.rs");
}
