fn main() {
    // Version information and a standard manifest for ddm-host.exe, like
    // DownloadDeskManager.exe has: antivirus programs trust a program more when it
    // says who made it and what it is.
    #[cfg(windows)]
    {
        let version = env!("CARGO_PKG_VERSION");
        let mut res = winresource::WindowsResource::new();
        res.set_icon("../app/icon.ico");
        res.set("ProductName", "Download Desk Manager v3");
        res.set("FileDescription", "Download Desk Manager browser helper");
        res.set("CompanyName", "SaBou");
        res.set("LegalCopyright", "All Rights Reserved © SaBou");
        res.set("OriginalFilename", "ddm-host.exe");
        res.set("InternalName", "ddm-host");
        res.set("ProductVersion", version);
        res.set("FileVersion", version);
        res.set_manifest(
            r#"<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<assembly xmlns="urn:schemas-microsoft-com:asm.v1" manifestVersion="1.0">
  <assemblyIdentity type="win32" name="SaBou.DownloadDeskManager.Host" version="3.0.0.0" processorArchitecture="*"/>
  <description>Download Desk Manager - the helper a browser starts to talk to the program</description>
  <trustInfo xmlns="urn:schemas-microsoft-com:asm.v3">
    <security>
      <requestedPrivileges>
        <requestedExecutionLevel level="asInvoker" uiAccess="false"/>
      </requestedPrivileges>
    </security>
  </trustInfo>
  <compatibility xmlns="urn:schemas-microsoft-com:compatibility.v1">
    <application>
      <supportedOS Id="{8e0f7a12-bfb3-4fe8-b9a5-48fd50a15a9a}"/>
    </application>
  </compatibility>
</assembly>
"#,
        );
        if let Err(e) = res.compile() {
            println!("cargo:warning=could not embed the version information: {e}");
        }
    }
}
