//! Cross-platform on-device multilingual neural TTS & zero-shot voice cloning via
//! `Pokka 1.1` (`bgub/pokka`, pure-Rust `pokka-core` runtime with ARM64 NEON / x86_64 AVX2
//! SIMD and automatic zero-SDK dynamic CUDA on Windows).
//!
//! Centralizes across macOS, iOS, Android, and Windows:
//! - Dual-tier model manifests (`Pokka Mini` ~162 MB / 15 languages; `Pokka Standard` ~497 MB / 25 languages incl. Cantonese)
//! - BCP 47 language & accent normalization (`en-US`/`en-GB`/`en-AU`, `pt-BR`/`pt-PT`, `ar-*`, `zh`, `yue`, ...)
//! - 40 built-in studio voice specs with localized names and neutral summaries
//! - Long-form sentence chunking, 24 kHz mono float32 synthesis, loudness normalization, and attention DTW word timings
//! - Streaming PCM + live word timestamps with instant atomic cancellation
//! - Transcript-free local voice cloning (VAD-packed up to 10 s active speech -> compact `.pkv` latent file)

use std::collections::HashMap;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use pokka_core::align::AttentionCapture;
use pokka_core::{
    ChunkAccumulator, DEFAULT_FADE_SAMPLES, DEFAULT_MAX_PAUSE_SAMPLES, GenParams, PokkaFrontend,
    Runtime, SilenceStopMonitor, StreamSilenceTrimmer, default_chunk_max_steps,
    filter_silence_stop, pause_samples, short_chunk_silence_samples, vad_pack_voice,
};
use serde::{Deserialize, Serialize};

use crate::drama::CharacterGender;

pub const POKKA_SAMPLE_RATE: u32 = 24_000;

const MAX_CLONE_ACTIVE_SAMPLES: usize = 10 * 24_000;
const MIN_CLONE_ACTIVE_SAMPLES: usize = 12_000; // 0.5 s
const PKV_MAGIC: &[u8; 4] = b"PKV1";
const VOICE_LATENT_DIM: usize = 32;

const MINI_LANGUAGES: [&str; 15] = [
    "zh", "en", "ja", "ko", "fr", "de", "es", "it", "pt", "ru", "ar", "hi", "cs", "uk", "fa",
];

const STANDARD_LANGUAGES: [&str; 25] = [
    "zh", "yue", "en", "ja", "ko", "fr", "de", "es", "it", "pt", "ru", "ar", "hi", "cs", "uk",
    "fa", "tr", "id", "pl", "nl", "vi", "sv", "ur", "th", "bn",
];

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize, uniffi::Enum)]
pub enum PokkaTier {
    Mini,
    Standard,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum PokkaCompute {
    Cpu,
    Cuda,
    Metal,
    WebGpu,
}

impl PokkaCompute {
    fn from_runtime_name(name: &str) -> Self {
        match name {
            "cuda" => Self::Cuda,
            "metal" => Self::Metal,
            "wgpu" => Self::WebGpu,
            _ => Self::Cpu,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum PokkaErrorKind {
    InvalidArg,
    NotFound,
    InvalidModel,
    InvalidVoice,
    UnsupportedLanguage,
    Cancelled,
    Internal,
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum PokkaError {
    #[error("{detail}")]
    Failed { kind: PokkaErrorKind, detail: String },
}

impl PokkaError {
    fn new(kind: PokkaErrorKind, detail: impl Into<String>) -> Self {
        Self::Failed { kind, detail: detail.into() }
    }
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct PokkaVoiceSpec {
    /// Stable voice identifier (`"pokka.zh"`, `"pokka.en-us-f"`, `"pokka.yue"`, ...).
    pub id: String,
    /// Preset key inside `voices/presets/<voice_key>.safetensors`.
    pub voice_key: String,
    /// Localized display name shown in voice pickers.
    pub name: String,
    /// Primary ISO 639-1 / ISO 639-3 language code (`"zh"`, `"yue"`, `"en"`, ...).
    pub lang: String,
    /// Optional accent / dialect tag (`"en-US"`, `"en-GB"`, `"en-AU"`, `"ar-MSA"`, or empty).
    pub variety: String,
    pub gender: CharacterGender,
    /// Default recommended narrator for this language.
    pub narrator: bool,
    /// Included in the Pokka Mini (15-language, 30-voice) tier.
    pub mini: bool,
    /// Concise timbre summary.
    pub summary: String,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct PokkaWord {
    pub text: String,
    pub start_s: f64,
    pub end_s: f64,
}

#[derive(Clone, Debug, uniffi::Record)]
pub struct PokkaAudio {
    pub samples: Vec<f32>,
    pub sample_rate: u32,
    pub words: Vec<PokkaWord>,
    pub compute: PokkaCompute,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct PokkaManifestFile {
    /// Path relative to the Pokka bundle directory (e.g. `"model.safetensors"`, `"assets/en_pos.bin.gz"`).
    pub rel_path: String,
    pub size_bytes: u64,
    /// Lowercase hex SHA-256 digest verified after download.
    pub sha256: String,
}

#[uniffi::export(callback_interface)]
pub trait PokkaStreamSink: Send + Sync {
    /// Receives a 24 kHz mono PCM chunk. Return `false` to abort synthesis immediately.
    fn on_audio(&self, samples: Vec<f32>, sample_rate: u32) -> bool;
    /// Receives a live word timestamp aligned to the emitted waveform.
    fn on_word(&self, word: PokkaWord);
}

// ============================================================================
// Exact verified HuggingFace (`bgub/pokka`, v1.1) file manifests
// ============================================================================

const SHARED_FILES: &[(&str, u64, &str)] = &[
    ("assets/en_gb.json.gz", 1_425_942, "d428710d59953a0025471750112ba8c60f2e9c355d6127cc3341d49097242a55"),
    ("assets/en_pos.bin.gz", 1_217_674, "bc01b62dbef62ebc5620f0b43671598dd4b2543bba663fc7e4ff4c46a21f5327"),
    ("assets/en_us.json.gz", 1_347_651, "321b89f9cb51f374bee52c06d29a12af8bace6319266568d37c61185163f99b0"),
    ("assets/fr_ipa.json.gz", 1_087_353, "48d90776a0cbcf27e947a4a48f24c73117ae3a2aba37d53ea1568740a9e3dae9"),
    ("assets/ru_stress.json.gz", 2_319_790, "c90d5eb5144d828b1ba92b423ead39d18c765eef3060e3345f5afb5688539901"),
    ("assets/zh_phrases.json.gz", 1_803_247, "b96fcd897a3e9c58260b51afbac017f6c9994fb1e1851205fc45f6a199a97837"),
    ("frontend-pin.json", 22_034, "a3079a793bba5eaf3c02d3e2b0283503d0d7a0dc83861bd37286e7e7d1cd40b1"),
    ("tokenizer-v5.json", 961_201, "631b948cc618319785a833f1d210b2d4c4278e7a2690cc0d559578e771036b46"),
    ("voices/presets/ar.safetensors", 8_624, "7cd2e8bf1fd64ee7e47c80219743727228f167bb92a3137eaad19eb292c3b87d"),
    ("voices/presets/cs.safetensors", 8_600, "5d13434450fb7aec5ecc6e247b5f42595e785e9e1e0914864de981dba593e779"),
    ("voices/presets/de.safetensors", 8_064, "ae3b7cd063d6e46017d70959df4f44ddc490850fa3519c76105e3f3490f08949"),
    ("voices/presets/en-au-m.safetensors", 8_608, "55945123010e36f855275dfdda94ac04ca15f609497daad2ef555a25b3fef396"),
    ("voices/presets/en-gb-f.safetensors", 8_608, "a751f195ef83bce4785d766a00def0a60134a8dc4699115de21ad01098ae3497"),
    ("voices/presets/en-gb-m.safetensors", 8_608, "4c4d727291d330dc415f79d0b247a0d00ca6677477eb75eb9fc30677f5159f1f"),
    ("voices/presets/en-gb-m2.safetensors", 8_608, "151a3a720d9350896836b28ef1ecafd3e61956b8bc072d43d31fbe1b6c9925b1"),
    ("voices/presets/en-gb-m3.safetensors", 6_296, "bf5104d9a2a7984f06797330b73848f049da648324b34b21afc5704e338b7d2c"),
    ("voices/presets/en-intl-f.safetensors", 8_608, "46e70765937a0d45d8a5e59133f45fec5f53676e48c603828c97f83a7b5c13b8"),
    ("voices/presets/en-intl-m.safetensors", 8_616, "2882f57827e82754390c290779cac03889acde3407a97132f44e582796eab0b5"),
    ("voices/presets/en-us-f.safetensors", 8_608, "be449ded6dae9556589dde9accdc56328596982e68df619246ee73a526fd2989"),
    ("voices/presets/en-us-f2.safetensors", 8_616, "b47676c4fb205cb32ae8b869f8787d30d54c2ded50cd62e2a0730eb6b257ab5a"),
    ("voices/presets/en-us-m.safetensors", 7_112, "c6087d75fbc9541d9a7697be533c83bc1f32cb2960104d879ecab9a6cdc207f5"),
    ("voices/presets/en-us-m2.safetensors", 8_616, "602350dde103ab48ba053445220bbbf92c23f1a3854cf4f312ee56c93b738247"),
    ("voices/presets/es-m.safetensors", 8_624, "9ab9640f3fac9adf05f9907c8b01f0c81a928f1fac09db6e4378f669cabfc6f1"),
    ("voices/presets/es.safetensors", 8_624, "287ce6401fcf41cd360a6396a89200ef327c99a036b8200f37f299bf1df0113c"),
    ("voices/presets/fa.safetensors", 8_568, "a833a0831d6aead58444c5a7dd1129a2ea5dec3543ac988719a14bff5df32ee4"),
    ("voices/presets/fr.safetensors", 8_056, "a58e1569d61615b6ee6ae48aa056803d665b25b8410e0bbcf7aaa403a100d006"),
    ("voices/presets/hi-m.safetensors", 8_584, "e64ce90eedf07c4950ccc3dd25dc087e1619e18a4f05e0ba82c3fad12e0a6d56"),
    ("voices/presets/hi.safetensors", 8_592, "143362e6ece2635639f54adcc57bd1920c9fe2497087d3bccb70d70b7a67762b"),
    ("voices/presets/it.safetensors", 8_616, "679f524fe0769eb3428b3fc3ad2fe53ce3591c514bb44804a65a704597390140"),
    ("voices/presets/ja-f.safetensors", 8_616, "5329c32d0710a25a4c457f90adb0cb001a443514fc9cad785f3f3724ceac2c0f"),
    ("voices/presets/ja.safetensors", 8_624, "8f2c217fc7eee69649d3f1cc82cb0aa01ac18f4c01e96ca7f800b06b128bdce1"),
    ("voices/presets/ko-f.safetensors", 7_344, "92e967f29a475d6794d9d37f1828f2fa189dc04b0da66957182defb7d3fd5459"),
    ("voices/presets/ko.safetensors", 8_616, "25680205d3c3cdc4ff418db7b933719a036a5147e675441df437c59316688881"),
    ("voices/presets/pt.safetensors", 8_624, "aa40e47ef166b881b024610d92178f53052787a0915748ae0533231f1c4d0fee"),
    ("voices/presets/ru-f.safetensors", 8_624, "2f5ef3e780ac2237c9b8bbee7a078979db67bf267f956a0d16363f615a2fd3c6"),
    ("voices/presets/ru.safetensors", 8_616, "dfd2c49b874690cab695c092841577facddf1063d36a2c009642852f34d17783"),
    ("voices/presets/uk.safetensors", 8_584, "535c1d68a21f67aa22550fc5009871597b36f57b7b258ac15d2e036ee54f4099"),
    ("voices/presets/zh.safetensors", 8_584, "ac9671f4f53fc58dc59d0d48b495043d9fea882678dc3a10547a15b78a501b2f"),
];

const MINI_ONLY_FILES: &[(&str, u64, &str)] = &[
    ("config.json", 1_687, "315296e750449ce832c087687698a7d61ffd7b29407d9e45d9b91c1812931cdf"),
    ("model.safetensors", 151_480_484, "67bc4bab4f51d418e4252bb4cdacfe4f68e52df6de38977519cc12731d7d869c"),
    ("voices/voices.json", 19_620, "59790571d77d2a0755769f8ffa9c86dd56fbc0e2f5da89b153944ced31081058"),
];

const STANDARD_ONLY_FILES: &[(&str, u64, &str)] = &[
    ("config.json", 1_683, "183e9f4f1f28b9685738e921cbb7b7d7678fb9758fb85e503b3e94f42cc7807d"),
    ("model.safetensors", 486_576_568, "6283fb01fecf1e36088b493928cdfebee317fa2e717dec37798f9823c4264e90"),
    ("voices/presets/bn.safetensors", 8_552, "28af1a02da5e5cf2c6cd9dde54934e20f727be27a8957d07ad41c0701e758c4e"),
    ("voices/presets/id.safetensors", 8_600, "31543bb7c389cdcb39120674329ab41b85207ad49d97db08fb5eaae747d43d92"),
    ("voices/presets/nl.safetensors", 8_592, "21e470b7c00ca2e3fb3f404b6dec0b0f18bc832b3d64ebe9a07fe78f78542fee"),
    ("voices/presets/pl.safetensors", 8_592, "94f32d073c1318cba8c482df269284af08f12d7a76bcaef3cd76ba8fc32d79fa"),
    ("voices/presets/sv.safetensors", 8_592, "1b28c02c1fd12fdf1276fa3813e3837e4fac8ae57c21c30bf43403800e925bd9"),
    ("voices/presets/th.safetensors", 8_592, "faf329f46ea5a6761db492c095761f9ee17e62ce8ed97354315558c117c3a12b"),
    ("voices/presets/tr.safetensors", 8_592, "ba19b2061113bbd51a2b43376e2fa894689860182e1cb1ccee1afc486ae7a489"),
    ("voices/presets/ur.safetensors", 8_592, "f74030d1a6c9b0f2addc87031c11de1fa15acb385b73e58d6ee51eb582491565"),
    ("voices/presets/vi.safetensors", 8_088, "76122734ab24c52a1baed597fddade3b72751a80833299bcd87c3ea4137668d3"),
    ("voices/presets/yue.safetensors", 8_600, "3e286f38d1dd35591308b836ae2c426315869beb2e17f8c6e98ae20e3f5286af"),
    ("voices/voices.json", 25_971, "615dabde306764eafbd84afba8a6a74f51e4f7ad661e0b83fb7453d7155beb7d"),
];

/// Returns the supported ISO language codes for the requested Pokka tier (15 for Mini, 25 for Standard).
#[uniffi::export]
pub fn pokka_supported_languages(tier: PokkaTier) -> Vec<String> {
    let slice: &[&str] = match tier {
        PokkaTier::Mini => &MINI_LANGUAGES,
        PokkaTier::Standard => &STANDARD_LANGUAGES,
    };
    slice.iter().map(|s| (*s).to_string()).collect()
}

/// Normalizes a BCP 47 language tag to a Pokka language or variety code
/// (e.g. `"en-GB"`, `"en-AU"`, `"en-US"`, `"pt-BR"`, `"ar-MSA"`, `"yue"`, `"zh"`).
#[uniffi::export]
pub fn pokka_normalize_language(raw: String) -> String {
    normalize_language_str(&raw).to_string()
}

fn normalize_language_str(raw: &str) -> &'static str {
    let norm = raw.trim().replace('_', "-").to_ascii_lowercase();
    if norm.is_empty() {
        return "zh";
    }
    if norm == "yue"
        || norm.starts_with("yue-")
        || norm == "zh-hk"
        || norm.starts_with("zh-hk-")
        || norm == "zh-mo"
        || norm.starts_with("zh-mo-")
        || norm == "zh-yue"
        || norm.starts_with("zh-yue-")
    {
        return "yue";
    }
    if norm == "en-gb" || norm.starts_with("en-gb-") {
        return "en-GB";
    }
    if norm == "en-au" || norm.starts_with("en-au-") {
        return "en-AU";
    }
    if norm == "pt-br" || norm.starts_with("pt-br-") {
        return "pt-BR";
    }
    if norm == "pt-pt" || norm.starts_with("pt-pt-") {
        return "pt-PT";
    }
    if norm == "ar-eg" || norm.starts_with("ar-eg-") {
        return "ar-EG";
    }
    if norm == "ar-lev"
        || norm.starts_with("ar-lev-")
        || norm == "ar-lb"
        || norm == "ar-sy"
        || norm == "ar-jo"
        || norm == "ar-ps"
    {
        return "ar-LEV";
    }
    if norm == "ar-glf"
        || norm.starts_with("ar-glf-")
        || norm == "ar-sa"
        || norm == "ar-ae"
        || norm == "ar-kw"
        || norm == "ar-qa"
    {
        return "ar-GLF";
    }
    if norm == "ar-mag"
        || norm.starts_with("ar-mag-")
        || norm == "ar-ma"
        || norm == "ar-dz"
        || norm == "ar-tn"
    {
        return "ar-MAG";
    }
    let primary = norm.split('-').next().unwrap_or("");
    match primary {
        "zh" | "cmn" => "zh",
        "en" => "en-US",
        "ja" | "jp" => "ja",
        "ko" => "ko",
        "fr" => "fr",
        "de" => "de",
        "es" => "es",
        "it" => "it",
        "pt" => "pt",
        "ru" => "ru",
        "ar" => "ar-MSA",
        "hi" => "hi",
        "cs" => "cs",
        "uk" => "uk",
        "fa" => "fa",
        "tr" => "tr",
        "id" => "id",
        "pl" => "pl",
        "nl" => "nl",
        "vi" => "vi",
        "sv" => "sv",
        "ur" => "ur",
        "th" => "th",
        "bn" => "bn",
        _ => "en-US",
    }
}

fn split_lang_variety(norm: &str) -> (&'static str, Option<&'static str>) {
    match norm {
        "en-US" => ("en", Some("en-US")),
        "en-GB" => ("en", Some("en-GB")),
        "en-AU" => ("en", Some("en-AU")),
        "pt-BR" => ("pt", Some("pt-BR")),
        "pt-PT" => ("pt", Some("pt-PT")),
        "ar-MSA" => ("ar", Some("ar-MSA")),
        "ar-EG" => ("ar", Some("ar-EG")),
        "ar-LEV" => ("ar", Some("ar-LEV")),
        "ar-GLF" => ("ar", Some("ar-GLF")),
        "ar-MAG" => ("ar", Some("ar-MAG")),
        "zh" => ("zh", None),
        "yue" => ("yue", None),
        "ja" => ("ja", None),
        "ko" => ("ko", None),
        "fr" => ("fr", None),
        "de" => ("de", None),
        "es" => ("es", None),
        "it" => ("it", None),
        "pt" => ("pt", None),
        "ru" => ("ru", None),
        "hi" => ("hi", None),
        "cs" => ("cs", None),
        "uk" => ("uk", None),
        "fa" => ("fa", None),
        "tr" => ("tr", None),
        "id" => ("id", None),
        "pl" => ("pl", None),
        "nl" => ("nl", None),
        "vi" => ("vi", None),
        "sv" => ("sv", None),
        "ur" => ("ur", None),
        "th" => ("th", None),
        "bn" => ("bn", None),
        _ => ("en", Some("en-US")),
    }
}

fn is_supported_tag_for_tier(raw: &str, tier: PokkaTier) -> bool {
    let norm = raw.trim().replace('_', "-").to_ascii_lowercase();
    if norm.is_empty() {
        return false;
    }
    if norm == "yue"
        || norm.starts_with("yue-")
        || norm == "zh-hk"
        || norm.starts_with("zh-hk-")
        || norm == "zh-mo"
        || norm.starts_with("zh-mo-")
        || norm == "zh-yue"
        || norm.starts_with("zh-yue-")
    {
        return tier == PokkaTier::Standard;
    }
    let primary = norm.split('-').next().unwrap_or("");
    let canonical = match primary {
        "cmn" => "zh",
        "jp" => "ja",
        other => other,
    };
    let slice: &[&str] = match tier {
        PokkaTier::Mini => &MINI_LANGUAGES,
        PokkaTier::Standard => &STANDARD_LANGUAGES,
    };
    slice.contains(&canonical)
}

/// Returns the exact verified file manifest for a Pokka tier (`Mini`: 41 files / ~162 MB; `Standard`: 51 files / ~497 MB).
#[uniffi::export]
pub fn pokka_tier_files(tier: PokkaTier) -> Vec<PokkaManifestFile> {
    let extra = match tier {
        PokkaTier::Mini => MINI_ONLY_FILES,
        PokkaTier::Standard => STANDARD_ONLY_FILES,
    };
    let mut out = Vec::with_capacity(SHARED_FILES.len() + extra.len());
    for &(rel_path, size_bytes, sha256) in SHARED_FILES.iter().chain(extra.iter()) {
        out.push(PokkaManifestFile {
            rel_path: rel_path.to_string(),
            size_bytes,
            sha256: sha256.to_string(),
        });
    }
    out.sort_by(|a, b| a.rel_path.cmp(&b.rel_path));
    out
}

/// Checks whether every required manifest file for `tier` exists in `dir` with the expected byte size.
#[uniffi::export]
pub fn pokka_tier_installed(dir: String, tier: PokkaTier) -> bool {
    let root = Path::new(&dir);
    if !root.is_dir() {
        return false;
    }
    for f in pokka_tier_files(tier) {
        let Ok(meta) = std::fs::metadata(root.join(&f.rel_path)) else {
            return false;
        };
        if !meta.is_file() || meta.len() != f.size_bytes {
            return false;
        }
    }
    true
}

/// Built-in studio voice catalog for `Pokka 1.1` (30 voices for Mini; 40 voices for Standard).
#[uniffi::export]
pub fn pokka_builtin_voices(tier: PokkaTier) -> Vec<PokkaVoiceSpec> {
    #[allow(clippy::type_complexity)]
    let raw: &[(&str, (&str, &str), &str, &str, CharacterGender, bool, bool, (&str, &str))] = &[
        // Mandarin & Cantonese
        ("zh", ("清岚", "Qinglan"), "zh", "", CharacterGender::F, true, true,
         ("清晰自然 · 默认中文女声", "Clear and natural · Default Mandarin female")),
        ("yue", ("粤明", "Yuet Ming"), "yue", "", CharacterGender::M, true, false,
         ("自然清晰 · 默认粤语男声", "Natural and clear · Default Cantonese male")),
        // English (11)
        ("en-us-f", ("Maya", "Maya"), "en", "en-US", CharacterGender::F, true, true,
         ("清晰自然 · 默认美式女声", "Clear and natural · Default US female")),
        ("en-us-f2", ("Hannah", "Hannah"), "en", "en-US", CharacterGender::F, false, true,
         ("温和明朗 · 美式女声", "Warm and bright · US female")),
        ("en-us-m", ("Daniel", "Daniel"), "en", "en-US", CharacterGender::M, true, true,
         ("沉稳清晰 · 美式男声", "Steady and clear · US male")),
        ("en-us-m2", ("Noah", "Noah"), "en", "en-US", CharacterGender::M, false, true,
         ("平和自然 · 美式男声", "Calm and natural · US/CA male")),
        ("en-gb-m", ("Oliver", "Oliver"), "en", "en-GB", CharacterGender::M, true, true,
         ("标准从容 · 英式男声", "Measured and crisp · UK male")),
        ("en-gb-f", ("Charlotte", "Charlotte"), "en", "en-GB", CharacterGender::F, false, true,
         ("优雅清晰 · 英式女声", "Refined and clear · UK female")),
        ("en-gb-m2", ("Stuart", "Stuart"), "en", "en-GB", CharacterGender::M, false, true,
         ("醇厚沉稳 · 英式男声", "Rich and steady · UK male")),
        ("en-gb-m3", ("Arthur", "Arthur"), "en", "en-GB", CharacterGender::M, false, true,
         ("清晰稳重 · 英式男声", "Clear narrative · UK male")),
        ("en-au-m", ("Liam", "Liam"), "en", "en-AU", CharacterGender::M, false, true,
         ("自然明快 · 澳式男声", "Natural and relaxed · AU male")),
        ("en-intl-f", ("Elena", "Elena"), "en", "en-US", CharacterGender::F, false, true,
         ("清澈平和 · 国际英语女声", "Clear and neutral · International female")),
        ("en-intl-m", ("Jeffrey", "Jeffrey"), "en", "en-US", CharacterGender::M, false, true,
         ("稳重平和 · 国际英语男声", "Calm and neutral · International male")),
        // Japanese (2)
        ("ja-f", ("结衣", "Yui"), "ja", "", CharacterGender::F, true, true,
         ("柔和清晰 · 默认日语女声", "Gentle and clear · Default Japanese female")),
        ("ja", ("健太", "Kenta"), "ja", "", CharacterGender::M, false, true,
         ("稳重自然 · 日语男声", "Steady and natural · Japanese male")),
        // Korean (2)
        ("ko-f", ("智妍", "Jiyeon"), "ko", "", CharacterGender::F, true, true,
         ("清澈自然 · 默认韩语女声", "Clear and natural · Default Korean female")),
        ("ko", ("民俊", "Minjun"), "ko", "", CharacterGender::M, false, true,
         ("沉稳清晰 · 韩语男声", "Calm and clear · Korean male")),
        // European & Shared-15
        ("fr", ("Claire", "Claire"), "fr", "", CharacterGender::F, true, true,
         ("自然清晰 · 默认法语女声", "Natural and clear · Default French female")),
        ("de", ("Thorsten", "Thorsten"), "de", "", CharacterGender::M, true, true,
         ("稳重清晰 · 默认德语男声", "Steady and clear · Default German male")),
        ("es", ("Sofía", "Sofía"), "es", "", CharacterGender::F, true, true,
         ("明朗自然 · 默认西语女声", "Bright and natural · Default Spanish female")),
        ("es-m", ("Mateo", "Mateo"), "es", "", CharacterGender::M, false, true,
         ("沉稳清晰 · 西语男声", "Steady and clear · Spanish male")),
        ("it", ("Giulia", "Giulia"), "it", "", CharacterGender::F, true, true,
         ("柔和自然 · 默认意语女声", "Warm and natural · Default Italian female")),
        ("pt", ("Lucas", "Lucas"), "pt", "", CharacterGender::M, true, true,
         ("自然清晰 · 默认葡语男声", "Natural and clear · Default Portuguese male")),
        ("ru", ("Dmitry", "Dmitry"), "ru", "", CharacterGender::M, true, true,
         ("沉稳清晰 · 默认俄语男声", "Steady and clear · Default Russian male")),
        ("ru-f", ("Anna", "Anna"), "ru", "", CharacterGender::F, false, true,
         ("清晰柔和 · 俄语女声", "Clear and gentle · Russian female")),
        ("ar", ("Layla", "Layla"), "ar", "ar-MSA", CharacterGender::F, true, true,
         ("自然清晰 · 默认阿拉伯语女声", "Clear and natural · Default Arabic female")),
        ("hi", ("Ananya", "Ananya"), "hi", "", CharacterGender::F, true, true,
         ("自然清晰 · 默认印地语女声", "Clear and natural · Default Hindi female")),
        ("hi-m", ("Rohan", "Rohan"), "hi", "", CharacterGender::M, false, true,
         ("稳重自然 · 印地语男声", "Steady and natural · Hindi male")),
        ("cs", ("Tereza", "Tereza"), "cs", "", CharacterGender::F, true, true,
         ("自然清晰 · 默认捷克语女声", "Natural and clear · Default Czech female")),
        ("uk", ("Tetiana", "Tetiana"), "uk", "", CharacterGender::F, true, true,
         ("清晰柔和 · 默认乌克兰语女声", "Clear and gentle · Default Ukrainian female")),
        ("fa", ("Sara", "Sara"), "fa", "", CharacterGender::F, true, true,
         ("柔和自然 · 默认波斯语女声", "Warm and natural · Default Persian female")),
        // Standard-only 9 (plus Cantonese above = 10)
        ("tr", ("Emre", "Emre"), "tr", "", CharacterGender::M, true, false,
         ("稳重清晰 · 默认土耳其语男声", "Steady and clear · Default Turkish male")),
        ("id", ("Budi", "Budi"), "id", "", CharacterGender::M, true, false,
         ("自然清晰 · 默认印尼语男声", "Natural and clear · Default Indonesian male")),
        ("pl", ("Jakub", "Jakub"), "pl", "", CharacterGender::M, true, false,
         ("稳重清晰 · 默认波兰语男声", "Steady and clear · Default Polish male")),
        ("nl", ("Bram", "Bram"), "nl", "", CharacterGender::M, true, false,
         ("自然清晰 · 默认荷兰语男声", "Natural and clear · Default Dutch male")),
        ("vi", ("Minh", "Minh"), "vi", "", CharacterGender::M, true, false,
         ("清晰自然 · 默认越南语男声", "Clear and natural · Default Vietnamese male")),
        ("sv", ("Erik", "Erik"), "sv", "", CharacterGender::M, true, false,
         ("平和清晰 · 默认瑞典语男声", "Calm and clear · Default Swedish male")),
        ("ur", ("Ayesha", "Ayesha"), "ur", "", CharacterGender::F, true, false,
         ("柔和自然 · 默认乌尔都语女声", "Warm and natural · Default Urdu female")),
        ("th", ("Narin", "Narin"), "th", "", CharacterGender::F, true, false,
         ("清晰自然 · 默认泰语女声", "Clear and natural · Default Thai female")),
        ("bn", ("Anika", "Anika"), "bn", "", CharacterGender::F, true, false,
         ("自然柔和 · 默认孟加拉语女声", "Natural and gentle · Default Bengali female")),
    ];

    raw.iter()
        .filter(|entry| tier == PokkaTier::Standard || entry.6)
        .map(|&(voice_key, (zh_name, en_name), lang, variety, gender, narrator, mini, (zh_sum, en_sum))| {
            PokkaVoiceSpec {
                id: format!("pokka.{voice_key}"),
                voice_key: voice_key.to_string(),
                name: crate::i18n::tr(zh_name, en_name),
                lang: lang.to_string(),
                variety: variety.to_string(),
                gender,
                narrator,
                mini,
                summary: crate::i18n::tr(zh_sum, en_sum),
            }
        })
        .collect()
}

// ============================================================================
// Compact `.pkv` binary latent format for local cloned voices
// ============================================================================

fn save_pkv_latents(path: &Path, latents: &[f32]) -> Result<(), PokkaError> {
    if latents.is_empty() || !latents.len().is_multiple_of(VOICE_LATENT_DIM) {
        return Err(PokkaError::new(
            PokkaErrorKind::InvalidVoice,
            "invalid encoded voice latent shape",
        ));
    }
    let frames = (latents.len() / VOICE_LATENT_DIM) as u32;
    let mut bytes = Vec::with_capacity(8 + latents.len() * 4);
    bytes.extend_from_slice(PKV_MAGIC);
    bytes.extend_from_slice(&frames.to_le_bytes());
    for &v in latents {
        bytes.extend_from_slice(&v.to_le_bytes());
    }
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)
            .map_err(|e| PokkaError::new(PokkaErrorKind::Internal, format!("mkdir failed: {e}")))?;
    }
    let tmp = path.with_extension("pkv.tmp");
    std::fs::write(&tmp, &bytes)
        .map_err(|e| PokkaError::new(PokkaErrorKind::Internal, format!("write voice failed: {e}")))?;
    std::fs::rename(&tmp, path)
        .map_err(|e| PokkaError::new(PokkaErrorKind::Internal, format!("commit voice failed: {e}")))?;
    Ok(())
}

fn load_pkv_latents(path: &Path) -> Result<Vec<f32>, PokkaError> {
    let bytes = std::fs::read(path)
        .map_err(|e| PokkaError::new(PokkaErrorKind::NotFound, format!("read voice failed: {e}")))?;
    if bytes.len() < 8 || &bytes[..4] != PKV_MAGIC {
        return Err(PokkaError::new(PokkaErrorKind::InvalidVoice, "unrecognized .pkv voice file"));
    }
    let frames = u32::from_le_bytes([bytes[4], bytes[5], bytes[6], bytes[7]]) as usize;
    let count = frames.saturating_mul(VOICE_LATENT_DIM);
    if frames == 0 || bytes.len() != 8 + count * 4 {
        return Err(PokkaError::new(PokkaErrorKind::InvalidVoice, "corrupted .pkv voice file"));
    }
    let mut out = Vec::with_capacity(count);
    for chunk in bytes[8..].chunks_exact(4) {
        out.push(f32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]));
    }
    Ok(out)
}

fn resample_to_24k(samples: &[f32], src_rate: u32) -> Vec<f32> {
    if src_rate == POKKA_SAMPLE_RATE || samples.is_empty() {
        return samples.to_vec();
    }
    let ratio = src_rate as f64 / POKKA_SAMPLE_RATE as f64;
    let out_len = ((samples.len() as f64) / ratio).round().max(1.0) as usize;
    let mut out = Vec::with_capacity(out_len);
    let last = samples.len() - 1;
    for i in 0..out_len {
        let pos = i as f64 * ratio;
        let idx = (pos as usize).min(last);
        let frac = (pos - idx as f64) as f32;
        let next = (idx + 1).min(last);
        out.push(samples[idx] + (samples[next] - samples[idx]) * frac);
    }
    out
}

fn clean_reference_pcm(samples: &[f32]) -> Vec<f32> {
    if samples.is_empty() {
        return Vec::new();
    }
    let mut sum = 0.0f64;
    for &s in samples {
        if s.is_finite() {
            sum += s as f64;
        }
    }
    let mean = (sum / samples.len() as f64) as f32;
    samples
        .iter()
        .map(|&s| if s.is_finite() { (s - mean).clamp(-1.0, 1.0) } else { 0.0 })
        .collect()
}

// ============================================================================
// PokkaEngine UniFFI Object
// ============================================================================

#[derive(uniffi::Object)]
pub struct PokkaEngine {
    runtime: Runtime,
    frontend: PokkaFrontend,
    tier: PokkaTier,
    synth_lock: Mutex<()>,
    cancelled: AtomicBool,
}

#[uniffi::export]
impl PokkaEngine {
    /// Opens a downloaded Pokka 1.1 bundle directory (`pokka-mini-q8` or `pokka-q8`).
    #[uniffi::constructor]
    pub fn open(bundle_dir: String) -> Result<Arc<Self>, PokkaError> {
        let dir = Path::new(&bundle_dir);
        if !dir.is_dir() || !dir.join("model.safetensors").is_file() {
            return Err(PokkaError::new(
                PokkaErrorKind::NotFound,
                format!("Pokka model directory incomplete: {bundle_dir}"),
            ));
        }
        let runtime = Runtime::new(dir, true, "auto")
            .map_err(|e| PokkaError::new(PokkaErrorKind::InvalidModel, e))?;
        let frontend = PokkaFrontend::from_bundle_dir(dir)
            .map_err(|e| PokkaError::new(PokkaErrorKind::InvalidModel, e))?;
        let tier = if runtime.num_layers() >= 20 {
            PokkaTier::Standard
        } else {
            PokkaTier::Mini
        };
        Ok(Arc::new(Self {
            runtime,
            frontend,
            tier,
            synth_lock: Mutex::new(()),
            cancelled: AtomicBool::new(false),
        }))
    }

    pub fn tier(&self) -> PokkaTier {
        self.tier
    }

    pub fn compute_backend(&self) -> PokkaCompute {
        PokkaCompute::from_runtime_name(self.runtime.name())
    }

    pub fn supports_language(&self, lang: String) -> bool {
        is_supported_tag_for_tier(&lang, self.tier)
    }

    pub fn cancel(&self) {
        self.cancelled.store(true, Ordering::Release);
    }

    /// Encodes a local reference recording (5-30 s, any sample rate, no transcript required)
    /// into a compact `.pkv` latent file via built-in Rust VAD (packing up to 10 s active speech).
    /// Returns the packed active speech duration in milliseconds.
    pub fn create_voice(
        &self,
        samples: Vec<f32>,
        sample_rate: u32,
        out_path: String,
    ) -> Result<u32, PokkaError> {
        if samples.is_empty() || !(8_000..=192_000).contains(&sample_rate) {
            return Err(PokkaError::new(
                PokkaErrorKind::InvalidArg,
                "invalid reference audio samples or sample rate",
            ));
        }
        let cleaned = clean_reference_pcm(&samples);
        let pcm24k = resample_to_24k(&cleaned, sample_rate);
        let packed = vad_pack_voice(&pcm24k, MAX_CLONE_ACTIVE_SAMPLES);
        if packed.len() < MIN_CLONE_ACTIVE_SAMPLES {
            return Err(PokkaError::new(
                PokkaErrorKind::InvalidVoice,
                "reference audio has less than 0.5 s of active speech",
            ));
        }
        let _guard = self
            .synth_lock
            .lock()
            .map_err(|_| PokkaError::new(PokkaErrorKind::Internal, "pokka engine mutex poisoned"))?;
        let latents = self
            .runtime
            .encode_voice(&packed)
            .map_err(|e| PokkaError::new(PokkaErrorKind::InvalidVoice, e))?;
        save_pkv_latents(Path::new(&out_path), &latents)?;
        let active_ms = ((packed.len() as f64 / POKKA_SAMPLE_RATE as f64) * 1000.0).round() as u32;
        Ok(active_ms)
    }

    /// Synthesizes text into 24 kHz mono float32 PCM (normalized to -20 LUFS) with word timings.
    /// `voice_ref` is either a built-in preset key (`"zh"`, `"pokka.en-us-f"`, ...) or a `.pkv` file path.
    pub fn synthesize(
        &self,
        voice_ref: String,
        text: String,
        text_lang: String,
        seed: u64,
    ) -> Result<PokkaAudio, PokkaError> {
        let trimmed = text.trim();
        if trimmed.is_empty() {
            return Ok(PokkaAudio {
                samples: Vec::new(),
                sample_rate: POKKA_SAMPLE_RATE,
                words: Vec::new(),
                compute: self.compute_backend(),
            });
        }

        let norm = normalize_language_str(&text_lang);
        let (lang, variety) = split_lang_variety(norm);
        if !is_supported_tag_for_tier(lang, self.tier) {
            return Err(PokkaError::new(
                PokkaErrorKind::UnsupportedLanguage,
                format!("language '{lang}' requires Pokka Standard"),
            ));
        }

        let voice_latents = self.resolve_voice_latents(&voice_ref, lang, variety)?;
        let voice_frames = voice_latents.len() / VOICE_LATENT_DIM;
        let chunks = self.plan_chunks(trimmed, lang, variety);
        if chunks.is_empty() {
            return Ok(PokkaAudio {
                samples: Vec::new(),
                sample_rate: POKKA_SAMPLE_RATE,
                words: Vec::new(),
                compute: self.compute_backend(),
            });
        }

        self.cancelled.store(false, Ordering::Release);
        let _guard = self
            .synth_lock
            .lock()
            .map_err(|_| PokkaError::new(PokkaErrorKind::Internal, "pokka engine mutex poisoned"))?;

        let base_seed = if seed == 0 { 470 } else { seed };
        let mut acc = ChunkAccumulator::new(DEFAULT_FADE_SAMPLES, Some(DEFAULT_MAX_PAUSE_SAMPLES));
        let n_chunks = chunks.len();

        for (ci, chunk) in chunks.into_iter().enumerate() {
            if self.cancelled.load(Ordering::Acquire) {
                return Err(PokkaError::new(PokkaErrorKind::Cancelled, "synthesis cancelled"));
            }
            let params = GenParams {
                temp: 0.25,
                max_steps: default_chunk_max_steps(chunk.ids.len()),
                chunk_frames: 4,
                seed: base_seed.wrapping_add(ci as u64),
                ..GenParams::default()
            };
            let mut cap = AttentionCapture::for_arch(
                voice_frames,
                chunk.ids.len(),
                self.runtime.num_layers(),
                self.runtime.num_heads(),
            );
            let mut monitor = chunk.max_silence.map(SilenceStopMonitor::new);
            let mut raw_pcm: Vec<f32> = Vec::new();
            let mut aborted = false;

            self.runtime
                .stream_with_attn(&chunk.ids, &voice_latents, &params, None, Some(&mut cap), |pcm| {
                    if self.cancelled.load(Ordering::Acquire) {
                        aborted = true;
                        return false;
                    }
                    let (keep, cont) = filter_silence_stop(&mut monitor, pcm);
                    if !keep.is_empty() {
                        raw_pcm.extend_from_slice(keep);
                    }
                    cont
                })
                .map_err(|e| PokkaError::new(PokkaErrorKind::Internal, e))?;

            if aborted || self.cancelled.load(Ordering::Acquire) {
                return Err(PokkaError::new(PokkaErrorKind::Cancelled, "synthesis cancelled"));
            }
            acc.push_chunk(
                &raw_pcm,
                Some(&cap),
                &chunk.spans,
                chunk.paragraph_end,
                ci + 1 == n_chunks,
            );
        }

        let normalized = crate::drama::kokoro::postprocess_pcm(&acc.pcm, POKKA_SAMPLE_RATE);
        let words = acc
            .words
            .into_iter()
            .map(|w| PokkaWord { text: w.word, start_s: w.start_s, end_s: w.end_s })
            .collect();
        Ok(PokkaAudio {
            samples: normalized,
            sample_rate: POKKA_SAMPLE_RATE,
            words,
            compute: self.compute_backend(),
        })
    }

    /// Streams 24 kHz mono PCM chunks and live word timestamps directly to `sink` as they are produced.
    pub fn synthesize_stream(
        &self,
        voice_ref: String,
        text: String,
        text_lang: String,
        seed: u64,
        sink: Box<dyn PokkaStreamSink>,
    ) -> Result<PokkaCompute, PokkaError> {
        let trimmed = text.trim();
        if trimmed.is_empty() {
            return Ok(self.compute_backend());
        }

        let norm = normalize_language_str(&text_lang);
        let (lang, variety) = split_lang_variety(norm);
        if !is_supported_tag_for_tier(lang, self.tier) {
            return Err(PokkaError::new(
                PokkaErrorKind::UnsupportedLanguage,
                format!("language '{lang}' requires Pokka Standard"),
            ));
        }

        let voice_latents = self.resolve_voice_latents(&voice_ref, lang, variety)?;
        let voice_frames = voice_latents.len() / VOICE_LATENT_DIM;
        let chunks = self.plan_chunks(trimmed, lang, variety);
        if chunks.is_empty() {
            return Ok(self.compute_backend());
        }

        self.cancelled.store(false, Ordering::Release);
        let _guard = self
            .synth_lock
            .lock()
            .map_err(|_| PokkaError::new(PokkaErrorKind::Internal, "pokka engine mutex poisoned"))?;

        let base_seed = if seed == 0 { 470 } else { seed };
        let n_chunks = chunks.len();
        let mut total_emitted_samples: usize = 0;
        let mut min_word_start_s: f64 = 0.0;

        for (ci, chunk) in chunks.into_iter().enumerate() {
            if self.cancelled.load(Ordering::Acquire) {
                return Err(PokkaError::new(PokkaErrorKind::Cancelled, "synthesis cancelled"));
            }
            let chunk_offset_samples = total_emitted_samples;
            let chunk_offset_s = chunk_offset_samples as f64 / POKKA_SAMPLE_RATE as f64;
            let (mut cap, live_words) = AttentionCapture::for_live_words(
                voice_frames,
                chunk.ids.len(),
                self.runtime.num_layers(),
                self.runtime.num_heads(),
                chunk.spans,
                chunk_offset_samples,
            );
            let params = GenParams {
                temp: 0.25,
                max_steps: default_chunk_max_steps(chunk.ids.len()),
                chunk_frames: 4,
                seed: base_seed.wrapping_add(ci as u64),
                ..GenParams::default()
            };
            let mut monitor = chunk.max_silence.map(SilenceStopMonitor::new);
            let mut trimmer = StreamSilenceTrimmer::new(DEFAULT_FADE_SAMPLES);
            let mut chunk_emitted_samples: usize = 0;
            let mut aborted = false;

            self.runtime
                .stream_with_attn(&chunk.ids, &voice_latents, &params, None, Some(&mut cap), |pcm| {
                    if self.cancelled.load(Ordering::Acquire) {
                        aborted = true;
                        return false;
                    }
                    let (keep, cont) = filter_silence_stop(&mut monitor, pcm);
                    if !keep.is_empty()
                        && let Some(trimmed_pcm) = trimmer.push(keep)
                        && !trimmed_pcm.is_empty()
                    {
                        chunk_emitted_samples += trimmed_pcm.len();
                        total_emitted_samples += trimmed_pcm.len();
                        if !sink.on_audio(trimmed_pcm, POKKA_SAMPLE_RATE) {
                            aborted = true;
                            return false;
                        }
                    }
                    let trim_map = trimmer.trim_map();
                    for mut w in live_words.drain() {
                        min_word_start_s = trim_map.remap_word(&mut w, chunk_offset_s, min_word_start_s);
                        sink.on_word(PokkaWord { text: w.word, start_s: w.start_s, end_s: w.end_s });
                    }
                    cont
                })
                .map_err(|e| PokkaError::new(PokkaErrorKind::Internal, e))?;

            if aborted || self.cancelled.load(Ordering::Acquire) {
                return Err(PokkaError::new(PokkaErrorKind::Cancelled, "synthesis cancelled"));
            }

            let final_trim_map = trimmer.trim_map();
            if let Some(tail) = trimmer.finish()
                && !tail.is_empty()
            {
                chunk_emitted_samples += tail.len();
                total_emitted_samples += tail.len();
                if !sink.on_audio(tail, POKKA_SAMPLE_RATE) {
                    return Err(PokkaError::new(PokkaErrorKind::Cancelled, "synthesis cancelled"));
                }
            }

            live_words.finish(chunk_emitted_samples);
            for mut w in live_words.drain() {
                min_word_start_s = final_trim_map.remap_word(&mut w, chunk_offset_s, min_word_start_s);
                sink.on_word(PokkaWord { text: w.word, start_s: w.start_s, end_s: w.end_s });
            }

            if ci + 1 < n_chunks {
                let gap = pause_samples(chunk.paragraph_end);
                if gap > 0 {
                    total_emitted_samples += gap;
                    if !sink.on_audio(vec![0.0f32; gap], POKKA_SAMPLE_RATE) {
                        return Err(PokkaError::new(PokkaErrorKind::Cancelled, "synthesis cancelled"));
                    }
                }
            }
        }

        Ok(self.compute_backend())
    }
}

struct PlannedChunk {
    ids: Vec<u32>,
    spans: Vec<pokka_core::WordSpan>,
    paragraph_end: bool,
    max_silence: Option<usize>,
}

impl PokkaEngine {
    fn resolve_voice_latents(
        &self,
        voice_ref: &str,
        lang: &str,
        variety: Option<&str>,
    ) -> Result<Vec<f32>, PokkaError> {
        let trimmed = voice_ref.trim();
        if trimmed.is_empty() {
            return self
                .runtime
                .resolve_voice(lang, variety)
                .map(|(_, slice)| slice.to_vec())
                .map_err(|e| PokkaError::new(PokkaErrorKind::InvalidVoice, e));
        }
        let path = Path::new(trimmed);
        if path.is_file() {
            return load_pkv_latents(path);
        }
        let key = trimmed.strip_prefix("pokka.").unwrap_or(trimmed);
        self.runtime
            .resolve_voice(key, variety)
            .map(|(_, slice)| slice.to_vec())
            .map_err(|e| PokkaError::new(PokkaErrorKind::InvalidVoice, e))
    }

    fn plan_chunks(&self, text: &str, lang: &str, variety: Option<&str>) -> Vec<PlannedChunk> {
        let max_tok = pokka_core::chunking::default_max_tokens(lang);
        let mut cache: HashMap<String, usize> = HashMap::new();
        let chunks = pokka_core::chunking::split_chunks(text, max_tok, true, 25, true, |s| {
            if let Some(&n) = cache.get(s) {
                return Ok::<usize, ()>(n);
            }
            let n = self.frontend.encode(lang, s, variety).len();
            cache.insert(s.to_string(), n);
            Ok(n)
        })
        .unwrap_or_default();

        chunks
            .into_iter()
            .filter_map(|chunk| {
                let (ids, spans) = self.frontend.encode_with_spans(lang, &chunk.text, variety);
                if ids.is_empty() {
                    return None;
                }
                let spans = chunk.words_in_source(text, &spans);
                let max_silence = short_chunk_silence_samples(&chunk.text, ids.len());
                Some(PlannedChunk {
                    ids,
                    spans,
                    paragraph_end: chunk.paragraph_end,
                    max_silence,
                })
            })
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn language_normalization_and_tier_support() {
        assert_eq!(pokka_normalize_language("zh-Hans".into()), "zh");
        assert_eq!(pokka_normalize_language("zh-TW".into()), "zh");
        assert_eq!(pokka_normalize_language("zh-HK".into()), "yue");
        assert_eq!(pokka_normalize_language("yue".into()), "yue");
        assert_eq!(pokka_normalize_language("en-GB".into()), "en-GB");
        assert_eq!(pokka_normalize_language("en-AU".into()), "en-AU");
        assert_eq!(pokka_normalize_language("en".into()), "en-US");
        assert_eq!(pokka_normalize_language("pt-BR".into()), "pt-BR");
        assert_eq!(pokka_normalize_language("ar".into()), "ar-MSA");

        assert_eq!(pokka_supported_languages(PokkaTier::Mini).len(), 15);
        assert_eq!(pokka_supported_languages(PokkaTier::Standard).len(), 25);
        assert!(is_supported_tag_for_tier("zh-Hans", PokkaTier::Mini));
        assert!(!is_supported_tag_for_tier("zh-HK", PokkaTier::Mini));
        assert!(is_supported_tag_for_tier("zh-HK", PokkaTier::Standard));
        assert!(is_supported_tag_for_tier("yue", PokkaTier::Standard));
    }

    #[test]
    fn builtin_voices_and_manifests_match_upstream_counts() {
        let mini_voices = pokka_builtin_voices(PokkaTier::Mini);
        let std_voices = pokka_builtin_voices(PokkaTier::Standard);
        assert_eq!(mini_voices.len(), 30);
        assert_eq!(std_voices.len(), 40);
        assert!(mini_voices.iter().all(|v| v.mini && v.id.starts_with("pokka.")));
        assert!(std_voices.iter().any(|v| v.id == "pokka.yue" && !v.mini));

        let mini_files = pokka_tier_files(PokkaTier::Mini);
        let std_files = pokka_tier_files(PokkaTier::Standard);
        assert_eq!(mini_files.len(), 41);
        assert_eq!(std_files.len(), 51);
        assert_eq!(mini_files.iter().map(|f| f.size_bytes).sum::<u64>(), 161_938_771);
        assert_eq!(std_files.iter().map(|f| f.size_bytes).sum::<u64>(), 497_126_594);
        assert!(mini_files.iter().all(|f| f.sha256.len() == 64));
        assert!(std_files.iter().all(|f| f.sha256.len() == 64));
    }

    #[test]
    fn pkv_roundtrip_and_resampling() {
        let dir = std::env::temp_dir().join(format!("yy-pokka-test-{}", getrandom::u64().unwrap()));
        std::fs::create_dir_all(&dir).unwrap();
        let pkv = dir.join("voice.pkv");

        let latents: Vec<f32> = (0..64).map(|i| (i as f32) * 0.125 - 4.0).collect();
        save_pkv_latents(&pkv, &latents).unwrap();
        let loaded = load_pkv_latents(&pkv).unwrap();
        assert_eq!(loaded, latents);

        // Corrupted file is rejected cleanly.
        std::fs::write(&pkv, b"BAD!").unwrap();
        assert!(load_pkv_latents(&pkv).is_err());

        // Resampling 48 kHz -> 24 kHz halves sample count cleanly.
        let src = vec![0.25f32; 48_000];
        let dst = resample_to_24k(&src, 48_000);
        assert_eq!(dst.len(), 24_000);
        assert!((dst[0] - 0.25).abs() < 1e-6);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn missing_bundle_returns_not_found() {
        let bogus = std::env::temp_dir().join("yy-pokka-does-not-exist-xyz");
        assert!(!pokka_tier_installed(bogus.to_string_lossy().into_owned(), PokkaTier::Mini));
        let err = PokkaEngine::open(bogus.to_string_lossy().into_owned()).err().unwrap();
        match err {
            PokkaError::Failed { kind, .. } => assert_eq!(kind, PokkaErrorKind::NotFound),
        }
    }

    #[test]
    #[ignore = "requires downloaded pokka-mini-q8 bundle in POKKA_SMOKE_DIR"]
    fn live_smoke_mini_synthesize_stream_and_clone() {
        let dir = std::env::var("POKKA_SMOKE_DIR").expect("set POKKA_SMOKE_DIR");
        assert!(pokka_tier_installed(dir.clone(), PokkaTier::Mini), "manifest incomplete in {dir}");
        let engine = PokkaEngine::open(dir.clone()).expect("open PokkaEngine");
        assert_eq!(engine.tier(), PokkaTier::Mini);
        assert!(engine.supports_language("zh-Hans".into()));
        assert!(!engine.supports_language("yue".into()));

        // 1. Offline Mandarin synthesis + word timestamps
        let zh = engine
            .synthesize("zh".into(), "你好，欢迎使用 Readly 离线语音。".into(), "zh-Hans".into(), 470)
            .expect("zh synth");
        assert_eq!(zh.sample_rate, 24_000);
        assert!(zh.samples.len() > 24_000, "zh audio too short: {}", zh.samples.len());
        let zh_rms = (zh.samples.iter().map(|s| (*s as f64) * (*s as f64)).sum::<f64>() / zh.samples.len() as f64).sqrt();
        assert!(zh_rms > 0.01, "zh audio silent: rms={zh_rms}");
        assert!(!zh.words.is_empty(), "expected zh word timestamps");

        // 2. Offline English synthesis
        let en = engine
            .synthesize("pokka.en-us-f".into(), "The morning rain had just stopped.".into(), "en-US".into(), 470)
            .expect("en synth");
        assert!(en.samples.len() > 24_000, "en audio too short: {}", en.samples.len());
        assert!(!en.words.is_empty(), "expected en word timestamps");

        // 3. Streaming synthesis + live word callbacks
        let sink_samples = Arc::new(Mutex::new(0usize));
        let sink_words = Arc::new(Mutex::new(Vec::<PokkaWord>::new()));
        struct SharedSink(Arc<Mutex<usize>>, Arc<Mutex<Vec<PokkaWord>>>);
        impl PokkaStreamSink for SharedSink {
            fn on_audio(&self, samples: Vec<f32>, sample_rate: u32) -> bool {
                assert_eq!(sample_rate, 24_000);
                *self.0.lock().unwrap() += samples.len();
                true
            }
            fn on_word(&self, word: PokkaWord) {
                self.1.lock().unwrap().push(word);
            }
        }
        engine
            .synthesize_stream(
                "en-gb-f".into(),
                "Shall we take the lift?".into(),
                "en-GB".into(),
                470,
                Box::new(SharedSink(sink_samples.clone(), sink_words.clone())),
            )
            .expect("stream synth");
        assert!(*sink_samples.lock().unwrap() > 12_000);
        assert!(!sink_words.lock().unwrap().is_empty());

        // 4. Transcript-free local voice cloning (.pkv) -> cross-lingual synthesis
        let pkv_path = Path::new(&dir).join("smoke-clone.pkv");
        let active_ms = engine
            .create_voice(zh.samples.clone(), 24_000, pkv_path.to_string_lossy().into_owned())
            .expect("create_voice");
        assert!(active_ms >= 500, "active_ms too small: {active_ms}");
        assert!(pkv_path.is_file());
        let cloned = engine
            .synthesize(
                pkv_path.to_string_lossy().into_owned(),
                "Now speaking with a cloned voice.".into(),
                "en-US".into(),
                470,
            )
            .expect("cloned synth");
        assert!(cloned.samples.len() > 24_000);
        let _ = std::fs::remove_file(&pkv_path);
    }
}
