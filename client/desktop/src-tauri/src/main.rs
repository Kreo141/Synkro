// Prevents additional console window on Windows in release builds.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

fn main() {
    // Detect isolated `--mirror-session` subprocess BEFORE initializing Tauri/GTK
    // so `winit` + `wgpu` owns its clean OS process main thread with zero event-loop conflict.
    if std::env::args().any(|arg| arg == "--mirror-session") {
        #[cfg(feature = "native-video")]
        {
            let code = synkro_desktop_lib::mirror::child::run_mirror_child_process();
            std::process::exit(code);
        }

        #[cfg(not(feature = "native-video"))]
        {
            eprintln!(
                "Synkro Desktop was built without the `native-video` feature; \
                 --mirror-session cannot launch."
            );
            std::process::exit(2);
        }
    }

    #[cfg(feature = "desktop-shell")]
    {
        synkro_desktop_lib::run();
    }

    #[cfg(not(feature = "desktop-shell"))]
    {
        eprintln!(
            "Synkro Desktop built without `desktop-shell` feature (contract/core headless mode). \
             Contract version: {}",
            synkro_desktop_lib::contracts::SYNKRO_CONTRACT_VERSION
        );
    }
}
