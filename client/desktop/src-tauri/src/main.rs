// Prevents additional console window on Windows in release builds.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

fn main() {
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
