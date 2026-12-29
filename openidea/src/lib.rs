//! Code Diff Inbox for OpenIDEA. The Git adapter is shared by the Wasm guest
//! and the native regression suite, which runs it against disposable repositories.

mod git;
mod review;
mod snapshot;

use openidea_plugin::Error;
use sha2::{Digest, Sha256};
use std::fmt::Write;

type Result<T> = std::result::Result<T, Error>;

/// Keys passed to the editor or persisted in plugin storage contain no raw paths.
/// Length framing keeps e.g. ["a", "bc"] distinct from ["ab", "c"].
fn fingerprint(parts: &[&str]) -> String {
    let mut hash = Sha256::new();
    for part in parts {
        hash.update((part.len() as u64).to_le_bytes());
        hash.update(part.as_bytes());
    }
    let mut key = String::with_capacity(64);
    for byte in hash.finalize() {
        write!(key, "{byte:02x}").expect("writing to a string");
    }
    key
}

#[cfg(test)]
mod tests;

mod app;
use app::Inbox;
openidea_plugin::register_plugin!(Inbox, views);

#[cfg(target_arch = "wasm32")]
mod native;
