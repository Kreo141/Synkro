//! Platform-independent Keyboard -> Android `KeyEvent` / `SBSP/1` Mapper (Task C-09).
//!
//! 100% headless-testable under `--no-default-features` without `winit`.
//! Under `#[cfg(feature = "native-video")]`, provides a thin `winit 0.30` adapter.

use crate::stream::protocol::{
    GlobalAction, InputKeyFrame, KeyAction, SBSP_MAX_INPUT_TEXT_BYTES,
};

/// Standard `android.view.KeyEvent.KEYCODE_*` constants.
pub mod android_keycode {
    pub const KEYCODE_BACK: u32 = 4;
    pub const KEYCODE_0: u32 = 7;
    pub const KEYCODE_1: u32 = 8;
    pub const KEYCODE_2: u32 = 9;
    pub const KEYCODE_3: u32 = 10;
    pub const KEYCODE_4: u32 = 11;
    pub const KEYCODE_5: u32 = 12;
    pub const KEYCODE_6: u32 = 13;
    pub const KEYCODE_7: u32 = 14;
    pub const KEYCODE_8: u32 = 15;
    pub const KEYCODE_9: u32 = 16;
    pub const KEYCODE_DPAD_UP: u32 = 19;
    pub const KEYCODE_DPAD_DOWN: u32 = 20;
    pub const KEYCODE_DPAD_LEFT: u32 = 21;
    pub const KEYCODE_DPAD_RIGHT: u32 = 22;
    pub const KEYCODE_A: u32 = 29;
    pub const KEYCODE_COMMA: u32 = 55;
    pub const KEYCODE_PERIOD: u32 = 56;
    pub const KEYCODE_TAB: u32 = 61;
    pub const KEYCODE_SPACE: u32 = 62;
    pub const KEYCODE_ENTER: u32 = 66;
    pub const KEYCODE_DEL: u32 = 67; // Backspace
    pub const KEYCODE_GRAVE: u32 = 68;
    pub const KEYCODE_MINUS: u32 = 69;
    pub const KEYCODE_EQUALS: u32 = 70;
    pub const KEYCODE_LEFT_BRACKET: u32 = 71;
    pub const KEYCODE_RIGHT_BRACKET: u32 = 72;
    pub const KEYCODE_BACKSLASH: u32 = 73;
    pub const KEYCODE_SEMICOLON: u32 = 74;
    pub const KEYCODE_APOSTROPHE: u32 = 75;
    pub const KEYCODE_SLASH: u32 = 76;
    pub const KEYCODE_PAGE_UP: u32 = 92;
    pub const KEYCODE_PAGE_DOWN: u32 = 93;
    pub const KEYCODE_ESCAPE: u32 = 111;
    pub const KEYCODE_FORWARD_DEL: u32 = 112; // Delete
    pub const KEYCODE_MOVE_HOME: u32 = 122;
    pub const KEYCODE_MOVE_END: u32 = 123;
    pub const KEYCODE_F1: u32 = 131;
}

/// Standard `android.view.KeyEvent.META_*` modifier bitmasks.
pub mod android_meta {
    pub const META_SHIFT_ON: u32 = 0x0000_0001;
    pub const META_ALT_ON: u32 = 0x0000_0002;
    pub const META_CTRL_ON: u32 = 0x0000_1000;
    pub const META_META_ON: u32 = 0x0001_0000;
}

/// Platform-independent keyboard modifier state.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct KeyModifiers {
    pub shift: bool,
    pub ctrl: bool,
    pub alt: bool,
    pub meta: bool,
}

impl KeyModifiers {
    #[must_use]
    pub const fn to_android_meta(self) -> u32 {
        let mut mask = 0u32;
        if self.shift {
            mask |= android_meta::META_SHIFT_ON;
        }
        if self.alt {
            mask |= android_meta::META_ALT_ON;
        }
        if self.ctrl {
            mask |= android_meta::META_CTRL_ON;
        }
        if self.meta {
            mask |= android_meta::META_META_ON;
        }
        mask
    }

    #[must_use]
    pub const fn has_command_modifier(self) -> bool {
        self.ctrl || self.alt || self.meta
    }
}

/// Platform-independent logical key classification.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LogicalKeyInput {
    Character(String),
    Enter,
    Backspace,
    Tab,
    Escape,
    Space,
    Delete,
    Home,
    End,
    PageUp,
    PageDown,
    ArrowUp,
    ArrowDown,
    ArrowLeft,
    ArrowRight,
    Function(u8),
    Unknown,
}

/// Outcome of mapping a desktop keyboard event to `SBSP/1` uplink actions.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MappedKeyAction {
    GlobalAction(GlobalAction),
    ToggleScreenOff,
    InputKey(InputKeyFrame),
    InputText(String),
    Ignore,
}

/// Translates an ASCII character (case-insensitive for `A..Z`) into an Android `KEYCODE_*`.
#[must_use]
pub fn ascii_char_to_android_keycode(ch: char) -> Option<u32> {
    match ch {
        'a'..='z' => Some(android_keycode::KEYCODE_A + (ch as u32 - 'a' as u32)),
        'A'..='Z' => Some(android_keycode::KEYCODE_A + (ch as u32 - 'A' as u32)),
        '0'..='9' => Some(android_keycode::KEYCODE_0 + (ch as u32 - '0' as u32)),
        ',' => Some(android_keycode::KEYCODE_COMMA),
        '.' => Some(android_keycode::KEYCODE_PERIOD),
        '`' => Some(android_keycode::KEYCODE_GRAVE),
        '-' => Some(android_keycode::KEYCODE_MINUS),
        '=' => Some(android_keycode::KEYCODE_EQUALS),
        '[' => Some(android_keycode::KEYCODE_LEFT_BRACKET),
        ']' => Some(android_keycode::KEYCODE_RIGHT_BRACKET),
        '\\' => Some(android_keycode::KEYCODE_BACKSLASH),
        ';' => Some(android_keycode::KEYCODE_SEMICOLON),
        '\'' => Some(android_keycode::KEYCODE_APOSTROPHE),
        '/' => Some(android_keycode::KEYCODE_SLASH),
        ' ' => Some(android_keycode::KEYCODE_SPACE),
        _ => None,
    }
}

/// Maps a desktop key press/release into an `SBSP/1` uplink action (`INPUT_KEY`, `INPUT_TEXT`,
/// `INPUT_GLOBAL_ACTION`, or `ToggleScreenOff`).
#[must_use]
pub fn map_key_event(
    key: &LogicalKeyInput,
    text: Option<&str>,
    pressed: bool,
    repeat: bool,
    mods: KeyModifiers,
) -> MappedKeyAction {
    // 1. Mirror window Alt+<key> shortcuts (triggered on key press only, never on release)
    if mods.alt && !mods.ctrl && !mods.meta {
        let shortcut = match key {
            LogicalKeyInput::ArrowLeft => Some(MappedKeyAction::GlobalAction(GlobalAction::Back)),
            LogicalKeyInput::ArrowUp => Some(MappedKeyAction::GlobalAction(GlobalAction::VolumeUp)),
            LogicalKeyInput::ArrowDown => {
                Some(MappedKeyAction::GlobalAction(GlobalAction::VolumeDown))
            }
            LogicalKeyInput::Character(s) => match s.to_ascii_lowercase().as_str() {
                "h" => Some(MappedKeyAction::GlobalAction(GlobalAction::Home)),
                "s" => Some(MappedKeyAction::GlobalAction(GlobalAction::Recents)),
                "n" => Some(MappedKeyAction::GlobalAction(
                    GlobalAction::NotificationsShade,
                )),
                "q" => Some(MappedKeyAction::GlobalAction(GlobalAction::QuickSettings)),
                "p" => Some(MappedKeyAction::GlobalAction(
                    GlobalAction::PowerWakeOrLock,
                )),
                "r" => Some(MappedKeyAction::GlobalAction(GlobalAction::RotateDevice)),
                "o" => Some(MappedKeyAction::ToggleScreenOff),
                _ => None,
            },
            _ => None,
        };
        if let Some(action) = shortcut {
            return if pressed && !repeat {
                action
            } else {
                MappedKeyAction::Ignore
            };
        }
    }

    // 2. Escape -> Android BACK global action (press only, without command modifiers)
    if matches!(key, LogicalKeyInput::Escape) && !mods.has_command_modifier() && !mods.shift {
        return if pressed && !repeat {
            MappedKeyAction::GlobalAction(GlobalAction::Back)
        } else {
            MappedKeyAction::Ignore
        };
    }

    let action = if pressed {
        KeyAction::Down
    } else {
        KeyAction::Up
    };
    let repeat_count = u32::from(repeat);
    let meta_state = mods.to_android_meta();

    // 3. Dedicated non-character navigation, editing, and function keys -> INPUT_KEY
    let special_keycode = match key {
        LogicalKeyInput::Enter => Some(android_keycode::KEYCODE_ENTER),
        LogicalKeyInput::Backspace => Some(android_keycode::KEYCODE_DEL),
        LogicalKeyInput::Tab => Some(android_keycode::KEYCODE_TAB),
        LogicalKeyInput::Space => Some(android_keycode::KEYCODE_SPACE),
        LogicalKeyInput::Escape => Some(android_keycode::KEYCODE_ESCAPE),
        LogicalKeyInput::Delete => Some(android_keycode::KEYCODE_FORWARD_DEL),
        LogicalKeyInput::Home => Some(android_keycode::KEYCODE_MOVE_HOME),
        LogicalKeyInput::End => Some(android_keycode::KEYCODE_MOVE_END),
        LogicalKeyInput::PageUp => Some(android_keycode::KEYCODE_PAGE_UP),
        LogicalKeyInput::PageDown => Some(android_keycode::KEYCODE_PAGE_DOWN),
        LogicalKeyInput::ArrowUp => Some(android_keycode::KEYCODE_DPAD_UP),
        LogicalKeyInput::ArrowDown => Some(android_keycode::KEYCODE_DPAD_DOWN),
        LogicalKeyInput::ArrowLeft => Some(android_keycode::KEYCODE_DPAD_LEFT),
        LogicalKeyInput::ArrowRight => Some(android_keycode::KEYCODE_DPAD_RIGHT),
        LogicalKeyInput::Function(n) if (1..=12).contains(n) => {
            Some(android_keycode::KEYCODE_F1 + u32::from(*n - 1))
        }
        _ => None,
    };
    if let Some(android_keycode) = special_keycode {
        return MappedKeyAction::InputKey(InputKeyFrame {
            action,
            android_keycode,
            repeat: repeat_count,
            meta_state,
        });
    }

    // 4. Command-modifier combos (e.g. Ctrl+A/C/V/X/Z) -> INPUT_KEY with Android META_* mask
    if mods.has_command_modifier() {
        if let LogicalKeyInput::Character(s) = key {
            if let Some(ch) = s.chars().next() {
                if let Some(android_keycode) = ascii_char_to_android_keycode(ch) {
                    return MappedKeyAction::InputKey(InputKeyFrame {
                        action,
                        android_keycode,
                        repeat: repeat_count,
                        meta_state,
                    });
                }
            }
        }
        return MappedKeyAction::Ignore;
    }

    // 5. Printable UTF-8 text without Ctrl/Alt/Meta:
    //    Route shifted punctuation & non-ASCII Unicode (or multi-char IME commits) via INPUT_TEXT
    //    so typing works accurately across international keyboard layouts.
    if let Some(txt) = text {
        if !txt.is_empty() && !txt.chars().all(char::is_control) {
            let is_direct_ascii_key = txt.len() == 1
                && txt
                    .chars()
                    .next()
                    .and_then(|c| {
                        if c.is_ascii_lowercase() || c.is_ascii_digit() {
                            Some(true)
                        } else if c.is_ascii_uppercase() {
                            Some(true)
                        } else {
                            // Unshifted ASCII punctuation directly maps to a single keycode;
                            // shifted punctuation like !@#$%^&*()_+?: uses INPUT_TEXT!
                            ascii_char_to_android_keycode(c).map(|_| true)
                        }
                    })
                    .unwrap_or(false);

            if !is_direct_ascii_key {
                if !pressed {
                    return MappedKeyAction::Ignore;
                }
                let truncated = truncate_utf8_bytes(txt, SBSP_MAX_INPUT_TEXT_BYTES);
                if !truncated.is_empty() {
                    return MappedKeyAction::InputText(truncated.to_owned());
                }
            }
        }
    }

    // 6. Standard ASCII letters, digits, and unshifted punctuation -> INPUT_KEY
    if let LogicalKeyInput::Character(s) = key {
        if let Some(ch) = s.chars().next() {
            if let Some(android_keycode) = ascii_char_to_android_keycode(ch) {
                let effective_meta = if ch.is_ascii_uppercase() {
                    meta_state | android_meta::META_SHIFT_ON
                } else {
                    meta_state
                };
                return MappedKeyAction::InputKey(InputKeyFrame {
                    action,
                    android_keycode,
                    repeat: repeat_count,
                    meta_state: effective_meta,
                });
            }
        }
    }

    MappedKeyAction::Ignore
}

fn truncate_utf8_bytes(s: &str, max_bytes: usize) -> &str {
    if s.len() <= max_bytes {
        return s;
    }
    let mut end = max_bytes;
    while end > 0 && !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

/// Accessibility has no raw key injection. Send printable text once on press,
/// retaining the existing shortcut and unsupported-key feedback paths.
#[cfg(any(test, feature = "native-video"))]
fn fallback_printable(
    key: &LogicalKeyInput,
    text: Option<&str>,
    pressed: bool,
    mods: KeyModifiers,
) -> Option<MappedKeyAction> {
    if mods.has_command_modifier() {
        return None;
    }
    let character = match key {
        LogicalKeyInput::Character(s) => text.unwrap_or(s.as_str()),
        LogicalKeyInput::Space => " ",
        _ => return None,
    };
    if !pressed || character.is_empty() || character.chars().any(char::is_control) {
        return Some(MappedKeyAction::Ignore);
    }
    Some(MappedKeyAction::InputText(
        truncate_utf8_bytes(character, SBSP_MAX_INPUT_TEXT_BYTES).to_owned(),
    ))
}

#[cfg(feature = "native-video")]
pub fn map_winit_key_event(
    event: &winit::event::KeyEvent,
    mods: winit::keyboard::ModifiersState,
    text_only: bool,
) -> MappedKeyAction {
    use winit::event::ElementState;
    use winit::keyboard::{Key, NamedKey};

    let logical = match &event.logical_key {
        Key::Character(s) => LogicalKeyInput::Character(s.to_string()),
        Key::Named(NamedKey::Enter) => LogicalKeyInput::Enter,
        Key::Named(NamedKey::Backspace) => LogicalKeyInput::Backspace,
        Key::Named(NamedKey::Tab) => LogicalKeyInput::Tab,
        Key::Named(NamedKey::Escape) => LogicalKeyInput::Escape,
        Key::Named(NamedKey::Space) => LogicalKeyInput::Space,
        Key::Named(NamedKey::Delete) => LogicalKeyInput::Delete,
        Key::Named(NamedKey::Home) => LogicalKeyInput::Home,
        Key::Named(NamedKey::End) => LogicalKeyInput::End,
        Key::Named(NamedKey::PageUp) => LogicalKeyInput::PageUp,
        Key::Named(NamedKey::PageDown) => LogicalKeyInput::PageDown,
        Key::Named(NamedKey::ArrowUp) => LogicalKeyInput::ArrowUp,
        Key::Named(NamedKey::ArrowDown) => LogicalKeyInput::ArrowDown,
        Key::Named(NamedKey::ArrowLeft) => LogicalKeyInput::ArrowLeft,
        Key::Named(NamedKey::ArrowRight) => LogicalKeyInput::ArrowRight,
        Key::Named(NamedKey::F1) => LogicalKeyInput::Function(1),
        Key::Named(NamedKey::F2) => LogicalKeyInput::Function(2),
        Key::Named(NamedKey::F3) => LogicalKeyInput::Function(3),
        Key::Named(NamedKey::F4) => LogicalKeyInput::Function(4),
        Key::Named(NamedKey::F5) => LogicalKeyInput::Function(5),
        Key::Named(NamedKey::F6) => LogicalKeyInput::Function(6),
        Key::Named(NamedKey::F7) => LogicalKeyInput::Function(7),
        Key::Named(NamedKey::F8) => LogicalKeyInput::Function(8),
        Key::Named(NamedKey::F9) => LogicalKeyInput::Function(9),
        Key::Named(NamedKey::F10) => LogicalKeyInput::Function(10),
        Key::Named(NamedKey::F11) => LogicalKeyInput::Function(11),
        Key::Named(NamedKey::F12) => LogicalKeyInput::Function(12),
        _ => LogicalKeyInput::Unknown,
    };

    let key_mods = KeyModifiers {
        shift: mods.shift_key(),
        ctrl: mods.control_key(),
        alt: mods.alt_key(),
        meta: mods.super_key(),
    };

    if text_only {
        if let Some(action) = fallback_printable(
            &logical,
            event.text.as_deref(),
            event.state == ElementState::Pressed,
            key_mods,
        ) {
            return action;
        }
    }
    map_key_event(
        &logical,
        event.text.as_deref(),
        event.state == ElementState::Pressed,
        event.repeat,
        key_mods,
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fallback_types_once_and_preserves_shortcuts() {
        let letter = LogicalKeyInput::Character("h".into());
        let plain = KeyModifiers::default();
        assert_eq!(
            fallback_printable(&letter, Some("H"), true, plain),
            Some(MappedKeyAction::InputText("H".into()))
        );
        assert_eq!(
            fallback_printable(&letter, None, false, plain),
            Some(MappedKeyAction::Ignore)
        );
        assert!(fallback_printable(&letter, Some("h"), true, KeyModifiers { alt: true, ..plain }).is_none());
        assert!(fallback_printable(&LogicalKeyInput::Enter, Some("\r"), true, plain).is_none());
    }

    #[test]
    fn maps_ascii_keys_modifiers_and_ctrl_shortcuts() {
        let ctrl = KeyModifiers {
            ctrl: true,
            ..Default::default()
        };
        assert_eq!(
            map_key_event(
                &LogicalKeyInput::Character("c".into()),
                None,
                true,
                false,
                ctrl
            ),
            MappedKeyAction::InputKey(InputKeyFrame {
                action: KeyAction::Down,
                android_keycode: android_keycode::KEYCODE_A + 2, // C
                repeat: 0,
                meta_state: android_meta::META_CTRL_ON,
            })
        );

        // Plain Enter, Backspace, Escape -> BACK, F1..F12
        assert_eq!(
            map_key_event(
                &LogicalKeyInput::Enter,
                Some("\r"),
                true,
                false,
                KeyModifiers::default()
            ),
            MappedKeyAction::InputKey(InputKeyFrame {
                action: KeyAction::Down,
                android_keycode: android_keycode::KEYCODE_ENTER,
                repeat: 0,
                meta_state: 0,
            })
        );
        assert_eq!(
            map_key_event(
                &LogicalKeyInput::Escape,
                None,
                true,
                false,
                KeyModifiers::default()
            ),
            MappedKeyAction::GlobalAction(GlobalAction::Back)
        );
        assert_eq!(
            map_key_event(
                &LogicalKeyInput::Function(12),
                None,
                true,
                false,
                KeyModifiers::default()
            ),
            MappedKeyAction::InputKey(InputKeyFrame {
                action: KeyAction::Down,
                android_keycode: android_keycode::KEYCODE_F1 + 11,
                repeat: 0,
                meta_state: 0,
            })
        );
    }

    #[test]
    fn routes_shifted_symbols_and_unicode_to_input_text() {
        let shift = KeyModifiers {
            shift: true,
            ..Default::default()
        };
        assert_eq!(
            map_key_event(
                &LogicalKeyInput::Character("@".into()),
                Some("@"),
                true,
                false,
                shift
            ),
            MappedKeyAction::InputText("@".into())
        );
        // Key release for INPUT_TEXT character is ignored so characters aren't duplicated
        assert_eq!(
            map_key_event(
                &LogicalKeyInput::Character("@".into()),
                Some("@"),
                false,
                false,
                shift
            ),
            MappedKeyAction::Ignore
        );

        // International UTF-8 character
        assert_eq!(
            map_key_event(
                &LogicalKeyInput::Character("é".into()),
                Some("é"),
                true,
                false,
                KeyModifiers::default()
            ),
            MappedKeyAction::InputText("é".into())
        );
    }

    #[test]
    fn maps_all_mirror_alt_shortcuts() {
        let alt = KeyModifiers {
            alt: true,
            ..Default::default()
        };
        assert_eq!(
            map_key_event(&LogicalKeyInput::ArrowLeft, None, true, false, alt),
            MappedKeyAction::GlobalAction(GlobalAction::Back)
        );
        assert_eq!(
            map_key_event(&LogicalKeyInput::Character("h".into()), None, true, false, alt),
            MappedKeyAction::GlobalAction(GlobalAction::Home)
        );
        assert_eq!(
            map_key_event(&LogicalKeyInput::Character("s".into()), None, true, false, alt),
            MappedKeyAction::GlobalAction(GlobalAction::Recents)
        );
        assert_eq!(
            map_key_event(&LogicalKeyInput::Character("n".into()), None, true, false, alt),
            MappedKeyAction::GlobalAction(GlobalAction::NotificationsShade)
        );
        assert_eq!(
            map_key_event(&LogicalKeyInput::Character("q".into()), None, true, false, alt),
            MappedKeyAction::GlobalAction(GlobalAction::QuickSettings)
        );
        assert_eq!(
            map_key_event(&LogicalKeyInput::Character("p".into()), None, true, false, alt),
            MappedKeyAction::GlobalAction(GlobalAction::PowerWakeOrLock)
        );
        assert_eq!(
            map_key_event(&LogicalKeyInput::Character("r".into()), None, true, false, alt),
            MappedKeyAction::GlobalAction(GlobalAction::RotateDevice)
        );
        assert_eq!(
            map_key_event(&LogicalKeyInput::ArrowUp, None, true, false, alt),
            MappedKeyAction::GlobalAction(GlobalAction::VolumeUp)
        );
        assert_eq!(
            map_key_event(&LogicalKeyInput::ArrowDown, None, true, false, alt),
            MappedKeyAction::GlobalAction(GlobalAction::VolumeDown)
        );
        assert_eq!(
            map_key_event(&LogicalKeyInput::Character("o".into()), None, true, false, alt),
            MappedKeyAction::ToggleScreenOff
        );
    }
}
