//! 이미지와 영상 모델. 대화 모델이 도구로 부른다. 추천 모델과, 실행 방법이 같은 계열의 모델을 쓸 수 있다.
use crate::app::App;
use crate::tools::{self, ToolResult};
use crate::util::*;
use serde_json::{json, Map, Value};
use std::path::{Path, PathBuf};
use std::time::Duration;
use tokio::io::AsyncReadExt;
use tokio_util::sync::CancellationToken;

/// 도구로 부르는 작업. 대화 프로파일의 media 에서 작업마다 쓸 프로파일을 정한다.
pub struct Task {
    pub id: &'static str,
    pub label: &'static str,
    pub tool: &'static str,
}
const fn task(id: &'static str, label: &'static str, tool: &'static str) -> Task {
    Task { id, label, tool }
}
pub const TASKS: [Task; 7] = [
    task("image", "이미지 생성", "generate_image"),
    task("edit", "이미지 수정", "edit_image"),
    task("upscale", "이미지 업스케일", "upscale_image"),
    task("video", "영상 생성", "generate_video"),
    task("v2v", "영상 수정", "edit_video"),
    task("talk", "음성 영상", "talking_video"),
    task("video_upscale", "영상 업스케일", "upscale_video"),
];
pub fn task_of(tool: &str) -> Option<&'static Task> {
    TASKS.iter().find(|t| t.tool == tool)
}

#[derive(Clone, Copy, PartialEq)]
pub enum Kind {
    /// 글이나 그림에서 만든다
    Diffusion,
    Esrgan,
    Seed,
}

pub struct Preset {
    /// 모델 id. 한 저장소에 쓰임이 다른 본체가 있으면 저장소 이름과 다르다.
    pub id: &'static str,
    pub repo: &'static str,
    pub name: &'static str,
    /// (종류, 본체 파일)
    pub variants: &'static [(&'static str, &'static str)],
    /// (저장소, 파일, 실행 옵션)
    pub parts: &'static [(&'static str, &'static str, &'static str)],
    pub tasks: &'static [&'static str],
    pub kind: Kind,
    /// 기본 단계. 0 이면 바꿀 수 없다.
    pub steps: i64,
    args: &'static [&'static str],
    /// 기본 크기와 크기의 단위
    pub size: (i64, i64),
    grid: i64,
    pub fps: i64,
    /// 프레임 수는 단위 × n + 나머지
    frames: (i64, i64),
    pub max_s: f64,
    /// 소리를 함께 만든다
    pub sound: bool,
    pub license: &'static str,
    /// 본체를 넘기는 옵션. "-m" 이면 부품까지 한 파일에 들어 있을 수 있다.
    main: &'static str,
    /// 몇 단계로 줄여 학습한 일정만 쓸 수 있다
    pub flash: bool,
    /// 영상 수정 모델마다 다른 쓰임 (화면에 보일 말, 모델에게 줄 설명, 지시문 쓰는 법)
    pub edits: (&'static str, &'static str, &'static str),
}

impl Preset {
    /// 본체에 든 것을 써도 되는 부품인지
    pub fn whole(&self) -> bool {
        self.main == "-m"
    }
    /// 영상을 다루는지
    pub fn fps_used(&self) -> bool {
        self.tasks.iter().any(|t| !matches!(*t, "image" | "edit" | "upscale"))
    }
}

const BASE: Preset = Preset {
    id: "",
    repo: "",
    name: "",
    variants: &[],
    parts: &[],
    tasks: &[],
    kind: Kind::Diffusion,
    steps: 0,
    args: &[],
    size: (1024, 1024),
    grid: 16,
    fps: 24,
    frames: (4, 1),
    max_s: 5.0,
    sound: false,
    license: "apache-2.0",
    main: "--diffusion-model",
    flash: false,
    edits: ("", "", ""),
};
const H3_PARTS: &[(&str, &str, &str)] = &[
    ("PrunaAI/P-H3-Image-Comfy", "text_encoders/p-h3-image_text_encoder_int8_convrot.safetensors", "--llm"),
    ("Comfy-Org/MiniMax-H3", "vae/minimax_h3_video_vae_int8_convrot.safetensors", "--vae"),
    ("Comfy-Org/MiniMax-H3", "vae/minimax_h3_audio_vae_fp32.safetensors", "--audio-vae"),
];
const H3: Preset = Preset {
    repo: "VideoRebirthAI/hyperflow-h3-flash",
    parts: H3_PARTS,
    steps: 6,
    args: &["--cfg-scale", "1", "--sampling-method", "euler", "--rng", "cpu"],
    size: (832, 480),
    grid: 32,
    frames: (17, 5),
    max_s: 10.0,
    sound: true,
    flash: true,
    license: "minimax-h3-community",
    ..BASE
};
const UMT5: (&str, &str, &str) = ("city96/umt5-xxl-encoder-gguf", "umt5-xxl-encoder-Q4_K_M.gguf", "--t5xxl");
const WAN21_VAE: (&str, &str, &str) = ("Comfy-Org/Wan_2.1_ComfyUI_repackaged", "split_files/vae/wan_2.1_vae.safetensors", "--vae");
/// Wan 이 권하는 부정 지시
const WAN_NEG: &str = "色调艳丽，过曝，静态，细节模糊不清，字幕，风格，作品，画作，画面，静止，整体发灰，最差质量，低质量，JPEG压缩残留，丑陋的，残缺的，多余的手指，画得不好的手部，画得不好的脸部，畸形的，毁容的，形态畸形的肢体，手指融合，静止不动的画面，杂乱的背景，三条腿，背景人很多，倒着走";

pub const PRESETS: [Preset; 9] = [
    Preset {
        id: "leejet/FLUX.2-klein-4B-GGUF",
        repo: "leejet/FLUX.2-klein-4B-GGUF",
        name: "FLUX.2 klein 4B",
        variants: &[("Q4_0", "flux-2-klein-4b-Q4_0.gguf"), ("Q8_0", "flux-2-klein-4b-Q8_0.gguf")],
        parts: &[
            ("unsloth/Qwen3-4B-GGUF", "Qwen3-4B-Q4_K_M.gguf", "--llm"),
            ("black-forest-labs/FLUX.2-small-decoder", "full_encoder_small_decoder.safetensors", "--vae"),
        ],
        tasks: &["image", "edit"],
        steps: 4,
        args: &["--cfg-scale", "1.0"],
        ..BASE
    },
    Preset {
        id: "leejet/Z-Image-Turbo-GGUF",
        repo: "leejet/Z-Image-Turbo-GGUF",
        name: "Z-Image-Turbo",
        variants: &[("Q4_0", "z_image_turbo-Q4_0.gguf"), ("Q8_0", "z_image_turbo-Q8_0.gguf")],
        parts: &[
            ("unsloth/Qwen3-4B-Instruct-2507-GGUF", "Qwen3-4B-Instruct-2507-Q4_K_M.gguf", "--llm"),
            ("Comfy-Org/z_image_turbo", "split_files/vae/ae.safetensors", "--vae"),
        ],
        tasks: &["image"],
        steps: 8,
        args: &["--cfg-scale", "1.0"],
        ..BASE
    },
    Preset {
        id: "Comfy-Org/SeedVR2",
        repo: "Comfy-Org/SeedVR2",
        name: "SeedVR2",
        variants: &[("3B", "diffusion_models/seedvr2_3b_int8_convrot.safetensors"), ("7B Sharp", "diffusion_models/seedvr2_7b_sharp_int8_convrot.safetensors")],
        parts: &[("Comfy-Org/SeedVR2", "vae/seedvr2_ema_vae_fp16.safetensors", "--vae")],
        tasks: &["upscale", "video_upscale"],
        kind: Kind::Seed,
        max_s: 30.0,
        ..BASE
    },
    Preset {
        id: "Comfy-Org/Real-ESRGAN_repackaged",
        repo: "Comfy-Org/Real-ESRGAN_repackaged",
        name: "Real-ESRGAN",
        variants: &[("x4plus", "RealESRGAN_x4plus.safetensors")],
        tasks: &["upscale"],
        kind: Kind::Esrgan,
        license: "bsd-3-clause",
        ..BASE
    },
    Preset {
        id: "VideoRebirthAI/hyperflow-h3-flash-fl2va",
        name: "MiniMax-H3 Flash",
        variants: &[("Q4_K_M", "fl2va_gguf/minimax_h3_fl2va_hyperflow_flash_14b-Q4_K_M.gguf"), ("Q8_0", "fl2va_gguf/minimax_h3_fl2va_hyperflow_flash_14b-Q8_0.gguf")],
        tasks: &["video"],
        ..H3
    },
    Preset {
        id: "VideoRebirthAI/hyperflow-h3-flash-ref2va",
        name: "MiniMax-H3 Flash Ref",
        variants: &[("Q4_K_M", "ref2va_gguf/minimax_h3_ref2va_hyperflow_flash_14b-Q4_K_M.gguf"), ("Q8_0", "ref2va_gguf/minimax_h3_ref2va_hyperflow_flash_14b-Q8_0.gguf")],
        tasks: &["v2v"],
        edits: (
            "일부 바꾸기",
            "changes things in the video (clothing, objects, people, background) and keeps the rest; cannot change the art style",
            "only the difference, as a fact that is true for the whole video, e.g. \"The woman's blazer is bright red\". Refer to the source as <Video 1> and to reference images as <Picture 1>, <Picture 2>",
        ),
        ..H3
    },
    Preset {
        id: "QuantStack/Wan2.2-TI2V-5B-GGUF",
        repo: "QuantStack/Wan2.2-TI2V-5B-GGUF",
        name: "Wan2.2 TI2V 5B",
        variants: &[("Q4_K_M", "Wan2.2-TI2V-5B-Q4_K_M.gguf"), ("Q8_0", "Wan2.2-TI2V-5B-Q8_0.gguf")],
        parts: &[("QuantStack/Wan2.2-TI2V-5B-GGUF", "VAE/Wan2.2_VAE.safetensors", "--vae"), UMT5],
        tasks: &["video"],
        steps: 20,
        args: &["--cfg-scale", "5.0", "--sampling-method", "euler", "--flow-shift", "5.0", "--vae-tiling"],
        size: (832, 480),
        ..BASE
    },
    Preset {
        id: "calcuis/wan-1.3b-gguf",
        repo: "calcuis/wan-1.3b-gguf",
        name: "Wan2.1 VACE 1.3B",
        variants: &[("Q8_0", "wan2.1-v3-vace-1.3b-q8_0.gguf")],
        parts: &[WAN21_VAE, UMT5],
        tasks: &["v2v"],
        edits: (
            "화풍 바꾸기",
            "redraws the whole video in another style following its outlines and motion; original colors and textures are lost",
            "the art style, e.g. \"A watercolor painting, loose brush strokes, soft colors\". Also fill in scene",
        ),
        steps: 20,
        args: &["--cfg-scale", "5.0", "--sampling-method", "euler", "--flow-shift", "3.0", "--vae-tiling", "-n", WAN_NEG],
        size: (832, 480),
        fps: 16,
        ..BASE
    },
    Preset {
        id: "QuantStack/Wan2.2-S2V-14B-GGUF",
        repo: "QuantStack/Wan2.2-S2V-14B-GGUF",
        name: "Wan2.2 S2V 14B",
        variants: &[("Q4_K_M", "Wan2.2-S2V-14B-Q4_K_M.gguf"), ("Q8_0", "Wan2.2-S2V-14B-Q8_0.gguf")],
        parts: &[
            ("Comfy-Org/Wan_2.2_ComfyUI_Repackaged", "split_files/audio_encoders/wav2vec2_large_english_fp16.safetensors", "--audio-encoder"),
            WAN21_VAE,
            UMT5,
        ],
        tasks: &["talk"],
        steps: 20,
        args: &["--cfg-scale", "6.0", "--sampling-method", "euler", "--flow-shift", "3.0", "--vae-tiling", "-n", WAN_NEG],
        // 832x480 은 2초에 30분쯤 걸린다
        size: (480, 288),
        fps: 16,
        ..BASE
    },
];

const AE: (&str, &str, &str) = ("Comfy-Org/z_image_turbo", "split_files/vae/ae.safetensors", "--vae");
const QWEN_VAE: (&str, &str, &str) = ("Comfy-Org/Qwen-Image_ComfyUI", "split_files/vae/qwen_image_vae.safetensors", "--vae");
const QWEN_VL: (&str, &str, &str) = ("mradermacher/Qwen2.5-VL-7B-Instruct-GGUF", "Qwen2.5-VL-7B-Instruct.Q4_K_M.gguf", "--llm");
/// 추천 모델은 없지만 직접 구성할 수 있는 계열
const FAMILIES: [Preset; 9] = [
    Preset {
        id: "sdxl",
        name: "SDXL",
        main: "-m",
        parts: &[("madebyollin/sdxl-vae-fp16-fix", "sdxl_vae.safetensors", "--vae")],
        tasks: &["image"],
        steps: 25,
        args: &["--cfg-scale", "6.0", "--sampling-method", "euler_a"],
        ..BASE
    },
    Preset {
        id: "sd15",
        name: "Stable Diffusion 1.5",
        main: "-m",
        tasks: &["image"],
        steps: 25,
        args: &["--cfg-scale", "7.0", "--sampling-method", "euler_a"],
        size: (512, 512),
        ..BASE
    },
    Preset {
        id: "flux1",
        name: "FLUX.1",
        parts: &[
            ("city96/t5-v1_1-xxl-encoder-gguf", "t5-v1_1-xxl-encoder-Q4_K_M.gguf", "--t5xxl"),
            ("comfyanonymous/flux_text_encoders", "clip_l.safetensors", "--clip_l"),
            AE,
        ],
        tasks: &["image"],
        steps: 20,
        args: &["--cfg-scale", "1.0", "--sampling-method", "euler"],
        ..BASE
    },
    Preset {
        id: "flux2-klein-9b",
        name: "FLUX.2 klein 9B",
        parts: &[
            ("unsloth/Qwen3-8B-GGUF", "Qwen3-8B-Q4_K_M.gguf", "--llm"),
            ("black-forest-labs/FLUX.2-small-decoder", "full_encoder_small_decoder.safetensors", "--vae"),
        ],
        tasks: &["image", "edit"],
        steps: 4,
        args: &["--cfg-scale", "1.0"],
        ..BASE
    },
    Preset {
        id: "qwen-image",
        name: "Qwen-Image",
        parts: &[QWEN_VL, QWEN_VAE],
        tasks: &["image"],
        steps: 20,
        args: &["--cfg-scale", "2.5", "--sampling-method", "euler", "--flow-shift", "3"],
        ..BASE
    },
    Preset {
        id: "qwen-image-edit",
        name: "Qwen-Image-Edit",
        parts: &[QWEN_VL, (QWEN_VL.0, "Qwen2.5-VL-7B-Instruct.mmproj-Q8_0.gguf", "--llm_vision"), QWEN_VAE],
        tasks: &["edit"],
        steps: 20,
        args: &["--cfg-scale", "2.5", "--sampling-method", "euler", "--flow-shift", "3"],
        ..BASE
    },
    Preset {
        id: "wan21-t2v",
        name: "Wan2.1 T2V",
        parts: &[WAN21_VAE, UMT5],
        tasks: &["video"],
        steps: 20,
        args: &["--cfg-scale", "6.0", "--sampling-method", "euler", "--flow-shift", "3.0", "--vae-tiling", "-n", WAN_NEG],
        size: (832, 480),
        fps: 16,
        ..BASE
    },
    Preset { id: "minimax-h3", name: "MiniMax-H3", tasks: &["video"], flash: false, steps: 20, ..H3 },
    Preset { id: "minimax-h3-ref", name: "MiniMax-H3 Ref", tasks: &["v2v"], flash: false, steps: 20, edits: PRESETS[5].edits, ..H3 },
];

/// 추천 모델과 계열. 설정의 모델 이름이 이 id 다.
pub fn all() -> impl Iterator<Item = &'static Preset> {
    PRESETS.iter().chain(&FAMILIES)
}
pub fn find(id: &str) -> Option<&'static Preset> {
    all().find(|p| p.id == id)
}
/// 저장소 이름과 태그로 계열을 짐작한다. 앞에 있는 것이 더 구체적이다.
pub fn guess(s: &str) -> Option<&'static Preset> {
    const HINTS: [(&[&str], &str); 24] = [
        (&["hyperflow", "h3", "ref2v"], "VideoRebirthAI/hyperflow-h3-flash-ref2va"),
        (&["hyperflow", "h3"], "VideoRebirthAI/hyperflow-h3-flash-fl2va"),
        (&["minimax", "h3", "ref2v"], "minimax-h3-ref"),
        (&["minimax", "h3"], "minimax-h3"),
        (&["seedvr2"], "Comfy-Org/SeedVR2"),
        (&["esrgan"], "Comfy-Org/Real-ESRGAN_repackaged"),
        (&["wan2.2", "s2v"], "QuantStack/Wan2.2-S2V-14B-GGUF"),
        (&["wan2.2", "5b"], "QuantStack/Wan2.2-TI2V-5B-GGUF"),
        (&["wan", "vace"], "calcuis/wan-1.3b-gguf"),
        (&["wan2.1", "t2v"], "wan21-t2v"),
        (&["qwen", "image", "edit"], "qwen-image-edit"),
        (&["qwen-image"], "qwen-image"),
        (&["qwen_image"], "qwen-image"),
        (&["z-image"], "leejet/Z-Image-Turbo-GGUF"),
        (&["z_image"], "leejet/Z-Image-Turbo-GGUF"),
        (&["zimage"], "leejet/Z-Image-Turbo-GGUF"),
        (&["klein", "9b"], "flux2-klein-9b"),
        (&["flux.2", "klein"], "leejet/FLUX.2-klein-4B-GGUF"),
        (&["flux.1"], "flux1"),
        (&["sdxl"], "sdxl"),
        (&["stable-diffusion-xl"], "sdxl"),
        (&["illustrious"], "sdxl"),
        (&["stable-diffusion-v1-5"], "sd15"),
        (&["sd15"], "sd15"),
    ];
    let s = s.to_lowercase();
    HINTS.iter().find(|h| h.0.iter().all(|w| s.contains(w))).and_then(|h| find(h.1))
}

/// 부품의 자리 이름. 사용자가 바꾼 부품을 두는 폴더 이름이기도 하다.
pub fn role(flag: &str) -> &str {
    flag.trim_start_matches('-')
}
pub fn part_label(flag: &str) -> &'static str {
    match role(flag) {
        "llm" | "t5xxl" => "텍스트 인코더",
        "clip_l" => "텍스트 인코더 (CLIP-L)",
        "llm_vision" => "이미지 인코더",
        "vae" => "VAE",
        "audio-vae" => "소리 VAE",
        "audio-encoder" => "소리 인코더",
        _ => "부품",
    }
}
/// 실행할 수 있는 형식의 파일인지
pub fn weights(f: &str) -> bool {
    let f = f.to_lowercase();
    f.ends_with(".safetensors") || f.ends_with(".gguf")
}
/// 쓸 부품 파일. 바꾼 것은 parts/<자리>/ 에 있고, 그 폴더가 비어 있으면 본체에 든 것을 쓴다.
fn part(dir: &Path, (_, file, flag): &(&str, &str, &str)) -> Option<PathBuf> {
    match std::fs::read_dir(dir.join("parts").join(role(flag))) {
        Ok(d) => d.flatten().map(|e| e.path()).find(|p| weights(&p.to_string_lossy())),
        Err(_) => Some(dir.join(file)),
    }
}
/// 이 조건에 맞는 모델들. 설정 항목을 그 모델에만 보일 때 쓴다.
pub fn models(f: impl Fn(&Preset) -> bool) -> Vec<&'static str> {
    all().filter(|p| f(p)).map(|p| p.id).collect()
}
pub fn tasks_json() -> Value {
    TASKS.iter().map(|t| json!({"id": t.id, "label": t.label, "models": models(|p| p.tasks.contains(&t.id))})).collect()
}

#[derive(Default)]
pub struct Job<'a> {
    pub prompt: &'a str,
    pub size: (i64, i64),
    pub seed: i64,
    pub out: PathBuf,
    /// 0 이면 그림
    pub frames: i64,
    pub refs: Vec<PathBuf>,
    pub first: Option<PathBuf>,
    pub last: Option<PathBuf>,
    /// 고칠 영상. 모델에 따라 그대로 참고하거나 윤곽선만 따른다.
    pub clip: Option<PathBuf>,
    pub audio: Option<PathBuf>,
    /// LoRA 를 모아 둔 임시 폴더
    pub loras: Option<PathBuf>,
}

fn multiple(n: i64, grid: i64) -> i64 {
    n.clamp(256, 2048) / grid * grid
}
fn frame_count(p: &Preset, s: f64) -> i64 {
    let (step, more) = p.frames;
    let n = (s.clamp(0.2, p.max_s) * p.fps as f64).round() as i64;
    ((n - more).max(step) + step / 2) / step * step + more
}

fn push<S: AsRef<str>>(v: &mut Vec<String>, a: &[S]) {
    v.extend(a.iter().map(|s| s.as_ref().to_string()));
}
fn path(p: &Path) -> String {
    p.to_string_lossy().into_owned()
}

/// sd-cli 에 넘길 인자
pub fn args(p: &Preset, settings: &Map<String, Value>, j: &Job) -> Vec<String> {
    let dir = Path::new(crate::config::text(settings, "model_dir"));
    let mut v: Vec<String> = vec![];
    push(&mut v, &[p.main, &path(&dir.join(crate::config::text(settings, "checkpoint")))]);
    for x in p.parts {
        if let Some(f) = part(dir, x) {
            push(&mut v, &[x.2, &path(&f)]);
        }
    }
    push(&mut v, p.args);
    // 같은 옵션이 두 번 있으면 뒤의 것을 쓴다
    if let Some(n) = settings.get("guidance").and_then(Value::as_f64).filter(|n| *n > 0.0) {
        push(&mut v, &["--cfg-scale", &n.to_string()]);
    }
    let neg = crate::config::text(settings, "negative");
    if !neg.trim().is_empty() {
        push(&mut v, &["-n", neg]);
    }
    if let Some(d) = &j.loras {
        push(&mut v, &["--lora-model-dir", &path(d)]);
    }
    let steps = match crate::config::int(settings, "steps") {
        0 => p.steps,
        n => n,
    };
    if p.flash {
        push(&mut v, &["--sigmas", &format!("hyperflow-h3-flash-{}", crate::config::text(settings, "steps_flash"))]);
    } else {
        push(&mut v, &["--steps", &steps.to_string()]);
    }
    push(&mut v, &["-W", &multiple(j.size.0, p.grid).to_string(), "-H", &multiple(j.size.1, p.grid).to_string(), "--seed", &j.seed.to_string()]);
    push(&mut v, &["--attn-type", "off,diffusion=flash"]);
    cpu(&mut v, settings);
    if j.frames > 0 {
        push(&mut v, &["-M", "vid_gen", "--fps", &p.fps.to_string(), "--video-frames", &j.frames.to_string()]);
    }
    for (flag, f) in [("-i", &j.first), ("--end-img", &j.last), ("--audio", &j.audio)] {
        if let Some(f) = f {
            push(&mut v, &[flag, &path(f)]);
        }
    }
    if let Some(c) = &j.clip {
        if p.sound {
            push(&mut v, &["--ref-video", &path(c)]);
        } else {
            let s = settings.get("strength").and_then(Value::as_f64).unwrap_or(STRENGTH);
            push(&mut v, &["--control-video", &path(c), "--vace-strength", &s.to_string()]);
        }
    }
    for r in &j.refs {
        push(&mut v, &["-r", &path(r)]);
    }
    push(&mut v, &["-o", &path(&j.out), "-p", j.prompt]);
    v
}
pub const STRENGTH: f64 = 0.7;

pub fn is_video(path: &str) -> bool {
    let l = path.to_lowercase();
    [".mp4", ".webm", ".mov", ".mkv", ".avi", ".m4v"].iter().any(|x| l.ends_with(x))
}
/// 영상의 앞부분 한 장면을 JPEG 로 준다. 엔진이 받아 둔 ffmpeg 가 없으면 실패한다.
pub async fn frame(app: &App, video: &str) -> Result<Vec<u8>, String> {
    let ff = ffmpeg(app).ok_or("영상을 보려면 영상 모델을 설치해야 합니다")?;
    if !Path::new(video).is_file() {
        return Err("파일이 없습니다".into());
    }
    let mut c = tokio::process::Command::new(ff);
    // thumbnail: 앞의 몇십 장 가운데 대표 장면. 검은 첫 장면을 피한다
    c.args(["-v", "error", "-nostdin", "-i", &format!("file:{video}"), "-vf", "thumbnail=48,scale='min(1024,iw)':-2", "-frames:v", "1", "-f", "mjpeg", "-"]);
    c.stdin(std::process::Stdio::null()).stderr(std::process::Stdio::null()).kill_on_drop(true);
    let o = tokio::time::timeout(Duration::from_secs(30), c.output()).await.map_err(|_| "영상을 읽는 데 너무 오래 걸립니다")?.map_err(|e| e.to_string())?;
    if o.stdout.is_empty() {
        return Err("영상을 읽을 수 없습니다".into());
    }
    Ok(o.stdout)
}

fn cpu(v: &mut Vec<String>, settings: &Map<String, Value>) {
    if crate::config::text(settings, "device") == "cpu" {
        push(v, &["--backend", "cpu"]);
    }
}

struct Up {
    factor: i64,
    seed: i64,
    /// 영상이면 fps 와 한 번에 함께 처리할 프레임 수
    clip: Option<(i64, i64)>,
}

fn upscale_args(p: &Preset, settings: &Map<String, Value>, from: &Path, to: &Path, u: &Up) -> Result<Vec<String>, String> {
    let at = |f: &str| path(&Path::new(crate::config::text(settings, "model_dir")).join(f));
    let main = at(crate::config::text(settings, "checkpoint"));
    let mut v = vec![];
    if p.kind == Kind::Esrgan {
        push(&mut v, &["-M", "upscale", "--upscale-model", &main, "-i", &path(from), "-o", &path(to), "--upscale-tile-size", "256"]);
    } else {
        let script = to.with_file_name("upscale.dgl");
        std::fs::write(&script, include_str!("../engines/seedvr2.dgl")).map_err(|e| e.to_string())?;
        let (fps, window) = u.clip.unwrap_or((24, 1));
        push(&mut v, &["-M", "dgl", "--script", &path(&script)]);
        for (k, x) in [
            ("dit_path", main),
            ("vae_path", p.parts.first().and_then(|x| part(Path::new(crate::config::text(settings, "model_dir")), x)).map_or(String::new(), |f| path(&f))),
            ("input_path", path(from)),
            ("output_path", path(to)),
            ("seed", u.seed.to_string()),
            ("factor", u.factor.to_string()),
            ("video", u.clip.is_some().to_string()),
            ("fps", fps.to_string()),
            ("window_size", window.to_string()),
        ] {
            push(&mut v, &["--dgl-arg", &format!("{k}={x}")]);
        }
    }
    cpu(&mut v, settings);
    Ok(v)
}

/// 어떤 작업에 쓸 수 있는 모델과 그 프로파일의 별명
pub struct Ready {
    pub task: &'static str,
    pub preset: &'static Preset,
    pub alias: String,
}

/// 이 대화 프로파일로 쓸 수 있는 것. 정해 둔 것이 없는 작업은 프로파일 순서대로 모두 쓸 수 있고 첫 번째가 기본이다.
pub fn available(app: &App, chat: &str) -> Vec<Ready> {
    let c = app.config();
    if crate::engine::installed(&app.paths, "sdcpp").is_none() {
        return vec![];
    }
    let ff = ffmpeg(app).is_some();
    let pins = c.cfg.profiles.iter().find(|p| p.id == chat).map(|p| &p.media);
    let all: Vec<_> = c.cfg.catalog.iter().filter(|e| c.cfg.instance(&e.id).is_some_and(|b| b.media())).filter_map(|e| Some((find(&e.model)?, e))).collect();
    let mut out = vec![];
    for t in TASKS.iter().filter(|t| ff || !matches!(t.id, "v2v" | "talk" | "video_upscale")) {
        let pin = pins.and_then(|p| p.get(t.id)).map(String::as_str);
        if pin == Some("off") {
            continue;
        }
        let fit: Vec<_> = all.iter().filter(|m| m.0.tasks.contains(&t.id)).collect();
        // 지운 프로파일을 가리키면 정하지 않은 것과 같다
        let pin = pin.filter(|p| fit.iter().any(|m| m.1.id == *p));
        out.extend(fit.iter().filter(|m| pin.is_none_or(|p| m.1.id == p)).map(|m| Ready { task: t.id, preset: m.0, alias: m.1.name.clone() }));
    }
    out
}

/// 영상 변환에 쓰는 ffmpeg. 영상 모델을 받을 때 함께 설치한다.
pub fn ffmpeg(app: &App) -> Option<PathBuf> {
    Some(crate::engine::tools(&app.paths).join("ffmpeg")).filter(|p| p.is_file())
}

const STOPPED: &str = "사용자가 중단했습니다";

/// 한 번의 실행에 함께 쓰는 것
struct Run<'a> {
    app: &'a App,
    /// 끝나면 지우는 임시 폴더
    dir: PathBuf,
    engine: PathBuf,
    ffmpeg: Option<PathBuf>,
    until: tokio::time::Instant,
    limit: u64,
    stop: &'a CancellationToken,
    emit: &'a (dyn Fn(&str) + Send + Sync),
}
impl Drop for Run<'_> {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}
impl Run<'_> {
    async fn sd(&self, a: &[String]) -> Result<(), String> {
        exec(self, &self.engine.join("sd-cli"), a).await.map(|_| ())
    }
    async fn ff<S: AsRef<str>>(&self, a: &[S]) -> Result<(), String> {
        let mut v = vec![];
        push(&mut v, &["-hide_banner", "-nostdin", "-v", "error", "-y"]);
        push(&mut v, a);
        exec(self, self.ffmpeg.as_ref().ok_or("영상 변환 도구가 없습니다. 백엔드를 다시 설치하세요")?, &v).await.map(|_| ())
    }
    /// (길이(초), 가로, 세로, fps, 소리가 있는지)
    async fn probe(&self, f: &Path) -> Result<Info, String> {
        let ff = self.ffmpeg.as_ref().ok_or("영상 변환 도구가 없습니다. 백엔드를 다시 설치하세요")?;
        let o = tokio::process::Command::new(ff).args(["-hide_banner", "-nostdin", "-i"]).arg(f).stdin(std::process::Stdio::null()).kill_on_drop(true).output();
        let o = tokio::time::timeout(Duration::from_secs(60), o).await.map_err(|_| "파일을 읽는 데 너무 오래 걸립니다")?.map_err(|e| e.to_string())?;
        Ok(info(&String::from_utf8_lossy(&o.stderr)))
    }
    /// 만든 영상에 소리를 붙여 어디서나 열리는 MP4 로 바꾼다
    async fn finish(&self, video: &Path, sound: Option<&Path>, out: &Path, hold: i64) -> Result<(), String> {
        let mut v = vec![];
        if video.extension().is_some_and(|e| e == "txt") {
            push(&mut v, &["-f", "concat", "-safe", "0"]);
        }
        push(&mut v, &["-i", &path(video)]);
        if let Some(s) = sound {
            push(&mut v, &["-i", &path(s), "-map", "0:v:0", "-map", if s == video { "0:a:0?" } else { "1:a:0?" }, "-c:a", "aac", "-b:a", "192k", "-shortest"]);
        } else {
            push(&mut v, &["-map", "0:v:0", "-an"]);
        }
        if hold > 0 {
            push(&mut v, &["-vf", &format!("trim=start_frame={hold},setpts=PTS-STARTPTS,tpad=start={hold}:start_mode=clone")]);
        }
        push(&mut v, &["-c:v", "libx264", "-preset", "medium", "-crf", "17", "-pix_fmt", "yuv420p", "-movflags", "+faststart", &path(out)]);
        self.ff(&v).await
    }
}

#[derive(Debug, PartialEq)]
struct Info {
    seconds: f64,
    size: Option<(i64, i64)>,
    fps: f64,
    audio: bool,
}
fn info(s: &str) -> Info {
    let get = |re: &str| regex::Regex::new(re).ok().and_then(|r| r.captures(s));
    let n = |c: &regex::Captures, i: usize| c[i].parse::<f64>().unwrap_or(0.0);
    Info {
        seconds: get(r"Duration: (\d+):(\d+):([\d.]+)").map_or(0.0, |c| n(&c, 1) * 3600.0 + n(&c, 2) * 60.0 + n(&c, 3)),
        size: get(r"Video: .*?[ ,](\d{2,5})x(\d{2,5})").map(|c| (n(&c, 1) as i64, n(&c, 2) as i64)),
        fps: get(r"Video: .*?([\d.]+) fps").map_or(0.0, |c| n(&c, 1)),
        audio: s.contains("Audio: "),
    }
}

/// 원본의 비율을 지키면서 모델에 맞는 넓이로
fn fitted(p: &Preset, from: Option<(i64, i64)>) -> (i64, i64) {
    from.map_or(p.size, |(w, h)| {
        let (w, h) = (w.max(1) as f64, h.max(1) as f64);
        let k = ((p.size.0 * p.size.1) as f64 / (w * h)).sqrt();
        let g = p.grid as f64;
        ((w * k / g).round() as i64 * p.grid, (h * k / g).round() as i64 * p.grid)
    })
}

/// 이미지나 영상을 만들어 프로젝트에 저장한다
pub async fn run(app: &App, chat: &str, root: &Path, tool: &str, a: &Value, stop: &CancellationToken, emit: &(dyn Fn(&str) + Send + Sync)) -> Result<ToolResult, String> {
    let task = task_of(tool).ok_or("없는 도구입니다")?.id;
    let all: Vec<_> = available(app, chat).into_iter().filter(|m| m.task == task).collect();
    let m = match a["model"].as_str().filter(|s| !s.is_empty()) {
        Some(n) => all
            .iter()
            .find(|m| m.alias.eq_ignore_ascii_case(n.trim()))
            .ok_or_else(|| format!("쓸 수 없는 모델입니다. 가능한 모델: {}", all.iter().map(|m| m.alias.as_str()).collect::<Vec<_>>().join(", ")))?,
        None => all.first().ok_or("이 작업을 할 수 있는 모델이 없습니다")?,
    };
    make(app, m, root, a, stop, emit).await
}

/// 원본을 보지 않고는 쓸 수 없는 모델로 영상을 고치려는가. 그렇다면 그 영상의 경로
pub fn must_look(app: &App, chat: &str, root: &Path, tool: &str, a: &Value) -> Option<String> {
    let task = task_of(tool)?.id;
    let n = a["model"].as_str().unwrap_or("").trim();
    let m = available(app, chat).into_iter().find(|m| m.task == task && (n.is_empty() || m.alias.eq_ignore_ascii_case(n)))?;
    let p = tools::resolve(root, a["video"].as_str()?).ok()?;
    (task == "v2v" && !m.preset.sound && p.is_file()).then(|| p.to_str().map(String::from)).flatten()
}

/// 정해진 프로파일로 한 번 만든다
async fn make(app: &App, m: &Ready, root: &Path, a: &Value, stop: &CancellationToken, emit: &(dyn Fn(&str) + Send + Sync)) -> Result<ToolResult, String> {
    let Ready { task, preset, alias } = m;
    let task = *task;
    let prompt = a["prompt"].as_str().unwrap_or("").trim();
    if prompt.is_empty() && preset.kind == Kind::Diffusion {
        return Err("prompt 가 필요합니다".into());
    }
    if prompt.contains('\0') || prompt.len() > 20_000 {
        return Err("prompt 가 올바르지 않습니다".into());
    }
    let input = |k: &str| -> Result<Option<PathBuf>, String> {
        let Some(s) = a[k].as_str().filter(|s| !s.is_empty()) else { return Ok(None) };
        let p = tools::resolve(root, s)?;
        if p.is_file() {
            Ok(Some(p))
        } else {
            Err(format!("파일이 없습니다: {s}"))
        }
    };
    let need = |k: &str| input(k)?.ok_or_else(|| format!("{k} 경로가 필요합니다"));
    let many = match &a["images"] {
        Value::Array(v) if v.len() <= 4 => v
            .iter()
            .map(|x| {
                let s = x.as_str().ok_or("이미지 경로가 필요합니다")?;
                tools::resolve(root, s).and_then(|p| if p.is_file() { Ok(p) } else { Err(format!("이미지가 없습니다: {s}")) })
            })
            .collect::<Result<Vec<_>, String>>()?,
        Value::Null => vec![],
        _ => return Err("images 는 경로 4개까지입니다".into()),
    };
    let video = !matches!(task, "image" | "edit" | "upscale");
    // 윤곽선만 보는 모델은 무엇이 보이는지 적어 주지 않으면 알아볼 수 없는 그림을 만든다
    let scene = a["scene"].as_str().unwrap_or("").trim();
    let outlined = task == "v2v" && !preset.sound;
    if outlined && scene.split_whitespace().count() < 5 {
        return Err("scene is required: this model only sees the outlines of the video. Look at the video with view_image if you can, describe every subject, the place and the colors, then call this tool again.".into());
    }
    let full = if outlined { format!("{}. {scene}", prompt.trim_end_matches(['.', ' '])) } else { prompt.to_string() };
    let prompt = full.as_str();
    // 지시에 적힌 LoRA 표시는 쓰지 않는다. 프로파일에서 고른 것만 붙인다
    let prompt = prompt.replace("<lora:", "<lora ");
    let prompt = prompt.as_str();
    let mut job = Job { prompt, seed: a["seed"].as_i64().filter(|n| *n >= 0).unwrap_or_else(|| now_ms() % 1_000_000_007), ..Default::default() };
    // 작업마다 원본이 되는 파일
    let source = match task {
        "edit" if many.is_empty() => return Err("images 에 1~4개의 경로가 필요합니다".into()),
        "upscale" => Some(need("image")?),
        "v2v" | "video_upscale" => Some(need("video")?),
        "talk" => {
            job.first = Some(need("image")?);
            Some(need("audio")?)
        }
        "video" => {
            (job.first, job.last) = (input("image")?, input("last_image")?);
            if job.last.is_some() && (!preset.sound || job.first.is_none()) {
                return Err("last_image 는 MiniMax-H3 에서 image 와 함께만 쓸 수 있습니다".into());
            }
            None
        }
        _ => None,
    };
    if matches!(task, "edit" | "v2v") {
        job.refs = many;
    }
    let ff = ffmpeg(app);
    let ext = if !video { ".png" } else if ff.is_some() { ".mp4" } else { ".webm" };
    let to = target(root, a["path"].as_str().unwrap_or(""), ext)?;

    let _one = tokio::select! {
        g = app.media_lock.lock() => g,
        _ = stop.cancelled() => return Err(STOPPED.into()),
    };
    let mut told = false;
    let c = app.config();
    let b = c.cfg.by_alias(alias).and_then(|e| c.cfg.backend(&e.backend_id)).ok_or("모델이 삭제됐습니다")?;
    loop {
        let r = {
            let _g = app.start_lock.lock().await;
            app.make_room(b).await
        };
        match r {
            // 다른 세션의 모델이 메모리를 쓰고 있으면 끝날 때까지 기다린다
            Err(e) if e.kind == crate::app::NO_ROOM => {
                if !std::mem::replace(&mut told, true) {
                    emit("메모리가 비기를 기다리는 중\n");
                }
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_secs(1)) => {}
                    _ = stop.cancelled() => return Err(STOPPED.into()),
                }
            }
            r => break r.map_err(|e| e.message)?,
        }
    }
    let r = b.resolved();
    let set = |k: &str| r.get(k).and_then(Value::as_f64).filter(|n| *n > 0.0);
    let asked = |k: &str| a[k].as_f64().filter(|n| *n > 0.0);
    let pick = |k: &str| asked(k).or(set(k)).or(crate::config::text(&r, k).parse().ok());
    let started = std::time::Instant::now();
    let limit = crate::config::int(&r, "timeout_s").max(10) as u64;
    let x = Run {
        app,
        dir: app.paths.state.join("media").join(new_id("run")),
        engine: crate::engine::dir(&app.paths, "sdcpp").join("current").canonicalize().map_err(|_| "이미지 엔진이 설치되어 있지 않습니다")?,
        ffmpeg: ff,
        until: tokio::time::Instant::now() + Duration::from_secs(limit),
        limit,
        stop,
        emit,
    };
    std::fs::create_dir_all(&x.dir).map_err(|e| e.to_string())?;
    let tmp = x.dir.join(format!("out{ext}"));
    let lead = r.get("prefix").and_then(Value::as_str).map(|s| s.replace(['<', '>'], " ")).unwrap_or_default();
    let lead = if lead.trim().is_empty() { String::new() } else { format!("{}, ", lead.trim().trim_end_matches(',')) };
    let (words, marks) = match preset.kind {
        Kind::Diffusion => crate::lora::attach(&app.paths, &r, &format!("{lead}{prompt}"), &x.dir.join("loras"))?,
        _ => Default::default(),
    };
    job.loras = (!marks.is_empty()).then(|| x.dir.join("loras"));
    let marked = format!("{words}{lead}{prompt}{marks}");
    job.prompt = &marked;
    let (width, height) = (pick("width").map(|n| n as i64), pick("height").map(|n| n as i64));
    let sized = |base: (i64, i64)| (width.unwrap_or(base.0), height.unwrap_or(base.1));
    let note = if preset.kind != Kind::Diffusion {
        let factor = pick("scale").map_or(2, |n| n as i64).clamp(2, 4);
        let src = source.ok_or("원본이 필요합니다")?;
        let u = Up { factor, seed: job.seed, clip: None };
        if video {
            x.upscale_video(preset, &r, &src, u, a, &tmp).await?
        } else {
            x.upscale_image(preset, &r, &src, u, &tmp).await?
        }
    } else if !video {
        let base = job.refs.first().and_then(|p| image::image_dimensions(p).ok()).map(|(w, h)| (w as i64, h as i64));
        job.size = sized(fitted(preset, base));
        job.out = tmp.clone();
        x.sd(&args(preset, &r, &job)).await?;
        made(preset, &job)
    } else {
        let mut seconds = pick("seconds").unwrap_or(if task == "video" { 2.0 } else { preset.max_s }).clamp(0.2, preset.max_s);
        let start = asked("start").unwrap_or(0.0);
        // 원본의 소리를 그대로 둘지, 새로 만든 소리를 쓸지
        let sound_on = r.get("sound").and_then(Value::as_bool).unwrap_or(true);
        let mut sound: Option<PathBuf> = None;
        let mut base = None;
        if let Some(src) = &source {
            let i = x.probe(src).await?;
            if i.seconds > 0.0 && start >= i.seconds {
                return Err(format!("start 가 길이({:.1}초)보다 깁니다", i.seconds));
            }
            if i.seconds > 0.0 {
                seconds = seconds.min(i.seconds - start);
            }
            let cut = [format!("{start:.3}"), format!("{seconds:.3}")];
            if i.audio {
                let f = x.dir.join("source.wav");
                x.ff(&["-ss", &cut[0], "-t", &cut[1], "-i", &path(src), "-vn", "-ac", "2", "-ar", "48000", "-c:a", "pcm_s16le", &path(&f)]).await?;
                sound = Some(f);
            }
            if task == "talk" {
                let s = sound.as_ref().ok_or("audio 파일에 소리가 없습니다")?;
                let f = x.dir.join("voice.wav");
                x.ff(&["-i", &path(s), "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", &path(&f)]).await?;
                job.audio = Some(f);
            } else {
                if i.size.is_none() {
                    return Err("영상 파일이 아닙니다".into());
                }
                let mut vf = format!("fps={},scale='min(1344,iw)':'min(1344,ih)':force_original_aspect_ratio=decrease:force_divisible_by=2", preset.fps);
                if !preset.sound {
                    vf.push_str(EDGES);
                }
                let f = x.dir.join("source.avi");
                let mut v = vec![];
                push(&mut v, &["-ss", &cut[0], "-t", &cut[1], "-i", &path(src), "-map", "0:v:0", "-map", "0:a:0?", "-vf", &vf]);
                push(&mut v, &["-c:v", "mjpeg", "-q:v", "2", "-pix_fmt", "yuvj420p", "-c:a", "pcm_s16le", &path(&f)]);
                x.ff(&v).await?;
                base = x.probe(&f).await?.size;
                job.clip = Some(f);
            }
        }
        if let Some(f) = &job.first {
            base = image::image_dimensions(f).ok().map(|(w, h)| (w as i64, h as i64));
        }
        job.size = sized(fitted(preset, base));
        job.frames = frame_count(preset, seconds);
        let tagged;
        if task == "v2v" {
            if preset.sound {
                // 모델은 이 표시로 원본을 가리킨다
                // "바꿔라" 라고만 쓰면 도중에 바뀌는 영상을 만들어, 처음부터 그런 영상이라고 적는다
                tagged = format!("The same video as <Video 1>, identical in scene, framing, motion and speech, except for one difference that is already there in every frame from the first to the last: {marked}");
                job.prompt = &tagged;
            } else {
                job.first = std::mem::take(&mut job.refs).into_iter().next();
            }
        }
        if x.ffmpeg.is_some() {
            job.out = x.dir.join("raw.avi");
            x.sd(&args(preset, &r, &job)).await?;
            let keep = match a["sound"].as_str() {
                Some("none") => None,
                Some("new") if preset.sound => Some(job.out.as_path()),
                _ => sound.as_deref().or((preset.sound && sound_on && source.is_none()).then_some(job.out.as_path())),
            };
            // Wan S2V 는 처음 몇 장이 지나치게 밝다. 소리와 어긋나지 않게 길이는 그대로 둔다
            x.finish(&job.out, keep, &tmp, if task == "talk" { 3 } else { 0 }).await?;
        } else {
            job.out = tmp.clone();
            x.sd(&args(preset, &r, &job)).await?;
        }
        format!("{}, {:.1} s", made(preset, &job), job.frames as f64 / preset.fps as f64)
    };
    if !std::fs::metadata(&tmp).is_ok_and(|m| m.len() > 0) {
        return Err("엔진이 결과를 만들지 못했습니다".into());
    }
    // 오래 걸리는 사이 바뀌었을 수 있으므로 자리를 다시 확인한다
    let to = target(root, to.to_str().ok_or("경로가 UTF-8 이 아닙니다")?, ext)?;
    std::fs::create_dir_all(to.parent().ok_or("저장할 폴더가 없습니다")?).map_err(|e| e.to_string())?;
    tools::resolve(root, to.to_str().unwrap_or(""))?;
    std::fs::copy(&tmp, &to).map_err(|e| format!("저장할 수 없습니다: {e}"))?;
    use std::os::unix::fs::PermissionsExt;
    let _ = std::fs::set_permissions(&to, std::fs::Permissions::from_mode(0o644));
    let rel = root.canonicalize().ok().and_then(|r| to.strip_prefix(r).ok().map(|p| p.to_string_lossy().into_owned())).unwrap_or_default();
    let mut out = ToolResult::done(format!("Saved {rel} ({note}, took {} s, model {alias})", started.elapsed().as_secs()), false);
    out.files = vec![json!({"path": to, "kind": if video { "video" } else { "image" }})];
    Ok(out)
}
/// 모델을 작게 한 번 실행해 결과가 나오는지 확인한다. 필요한 원본은 만들어 쓴다.
pub async fn trial(app: &App, id: &str, stop: &CancellationToken, emit: &(dyn Fn(&str) + Send + Sync)) -> Result<Value, String> {
    let c = app.config();
    let e = c.cfg.catalog.iter().find(|e| e.id == id).ok_or("프로파일을 찾을 수 없습니다")?;
    let preset = find(&e.model).ok_or("이미지·영상 프로파일이 아닙니다")?;
    let m = Ready { task: preset.tasks.first().ok_or("할 수 있는 작업이 없습니다")?, preset, alias: e.name.clone() };
    let dir = app.paths.state.join("trials").join(id);
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    let ff = ffmpeg(app);
    let run = |a: Vec<String>| {
        let ff = ff.clone();
        let dir = dir.clone();
        async move {
            let ff = ff.ok_or("영상 변환 도구가 없습니다. 백엔드를 다시 설치하세요")?;
            let o = tokio::process::Command::new(ff).args(["-hide_banner", "-nostdin", "-v", "error", "-y"]).args(a).current_dir(dir).stdin(std::process::Stdio::null()).kill_on_drop(true).output();
            let o = tokio::time::timeout(Duration::from_secs(60), o).await.map_err(|_| "영상 변환이 끝나지 않습니다")?.map_err(|e| e.to_string())?;
            if o.status.success() { Ok(()) } else { Err(clip(&String::from_utf8_lossy(&o.stderr), 500).to_string()) }
        }
    };
    let words = |s: &str| s.split(' ').map(String::from).collect::<Vec<_>>();
    let (w, h) = (preset.size.0 / 2, preset.size.1 / 2);
    let mut a = json!({"prompt": "A red apple on a wooden table, soft daylight", "path": "trial", "seed": 1, "seconds": 0.5});
    if preset.kind == Kind::Diffusion {
        let small = preset.size.0 <= 512;
        (a["width"], a["height"]) = if small { (json!(preset.size.0), json!(preset.size.1)) } else { (json!(w), json!(h)) };
    }
    if matches!(m.task, "edit" | "upscale" | "talk") {
        let n = if m.task == "upscale" { 128 } else { 512 };
        image::RgbImage::from_fn(n, n, |x, y| {
            let d = (x as f64 - n as f64 / 2.0).hypot(y as f64 - n as f64 / 2.0) < n as f64 / 4.0;
            if d { image::Rgb([200, 40, 40]) } else { image::Rgb([(x * 200 / n) as u8, 150, (y * 200 / n) as u8]) }
        })
        .save(dir.join("in.png"))
        .map_err(|e| e.to_string())?;
        if m.task == "edit" {
            (a["images"], a["prompt"]) = (json!(["in.png"]), json!("Make the circle blue"));
        } else {
            a["image"] = json!("in.png");
        }
    }
    if m.task == "talk" {
        run(words("-f lavfi -i sine=frequency=220:duration=1 in.wav")).await?;
        a["audio"] = json!("in.wav");
    }
    if m.task == "v2v" {
        run(words("-f lavfi -i testsrc2=size=480x288:rate=24:duration=1 -pix_fmt yuv420p in.mp4")).await?;
        (a["video"], a["prompt"], a["scene"]) = (json!("in.mp4"), json!("The background is blue"), json!("Colored bars and gradients on a test screen"));
    }
    let t = std::time::Instant::now();
    let r = make(app, &m, &dir, &a, stop, emit).await?;
    let out = PathBuf::from(r.files.first().and_then(|f| f["path"].as_str()).ok_or("결과가 없습니다")?);
    let mut image = out.clone();
    if r.files[0]["kind"] == "video" && ff.is_some() {
        image = dir.join("frame.png");
        run(vec!["-i".into(), path(&out), "-frames:v".into(), "1".into(), path(&image)]).await?;
    }
    Ok(json!({"path": out, "image": image, "kind": r.files[0]["kind"], "elapsed_ms": t.elapsed().as_millis() as u64}))
}

/// 원본의 움직임만 따르게 하는 윤곽선
const EDGES: &str = ",format=gray,gblur=1.3,edgedetect=low=0.1:high=0.25,format=yuvj420p";

fn made(p: &Preset, j: &Job) -> String {
    format!("{}x{}, seed {}", multiple(j.size.0, p.grid), multiple(j.size.1, p.grid), j.seed)
}

/// 엔진이 한 번에 다룰 수 있는 데이터(256 MiB)보다 조금 작게
const TENSOR: i64 = 240 << 20;

impl Run<'_> {
    async fn upscale_image(&self, p: &Preset, r: &Map<String, Value>, src: &Path, u: Up, out: &Path) -> Result<String, String> {
        let (w, h) = image::image_dimensions(src).map_err(|_| "읽을 수 없는 이미지입니다")?;
        let (w, h) = (w as i64, h as i64);
        let (tw, th) = (w * u.factor, h * u.factor);
        if tw.max(th) > 8192 || tw * th * 12 > TENSOR {
            return Err(format!("결과({tw}x{th})가 너무 큽니다. scale 을 줄이세요"));
        }
        let raw = self.dir.join("raw.png");
        self.sd(&upscale_args(p, r, src, &raw, &u)?).await?;
        let (raw, out) = (raw, out.to_path_buf());
        tokio::task::spawn_blocking(move || {
            // Real-ESRGAN 은 늘 네 배로 키운다
            if image::image_dimensions(&raw).is_ok_and(|d| d == (tw as u32, th as u32)) {
                return std::fs::rename(&raw, &out).map_err(|e| e.to_string());
            }
            let i = image::open(&raw).map_err(|e| e.to_string())?;
            i.resize_exact(tw as u32, th as u32, image::imageops::FilterType::Lanczos3).save(&out).map_err(|e| e.to_string())
        })
        .await
        .map_err(|e| e.to_string())??;
        Ok(format!("{w}x{h} -> {tw}x{th}"))
    }

    /// 긴 영상은 한 번에 처리할 수 있는 만큼씩 나눈다
    async fn upscale_video(&self, p: &Preset, r: &Map<String, Value>, src: &Path, mut u: Up, a: &Value, out: &Path) -> Result<String, String> {
        let i = self.probe(src).await?;
        if i.size.is_none() {
            return Err("영상 파일이 아닙니다".into());
        }
        let start = a["start"].as_f64().filter(|n| *n > 0.0).unwrap_or(0.0);
        if i.seconds > 0.0 && start >= i.seconds {
            return Err(format!("start 가 길이({:.1}초)보다 깁니다", i.seconds));
        }
        let left = i.seconds - start;
        let seconds = match a["seconds"].as_f64().filter(|n| *n > 0.0) {
            Some(n) => n.min(p.max_s),
            None if left > p.max_s => return Err(format!("한 번에 {}초까지 할 수 있습니다. start 와 seconds 로 나누세요", p.max_s)),
            None => p.max_s,
        };
        let fps = (i.fps.round() as i64).clamp(1, 60);
        let all = self.dir.join("source.avi");
        let mut v = vec![];
        push(&mut v, &["-ss", &format!("{start:.3}"), "-t", &format!("{seconds:.3}"), "-i", &path(src), "-map", "0:v:0", "-map", "0:a:0?"]);
        push(&mut v, &["-vf", &format!("fps={fps},scale='trunc(iw/2)*2':'trunc(ih/2)*2'"), "-c:v", "mjpeg", "-q:v", "1", "-qmin", "1", "-pix_fmt", "yuvj420p", "-c:a", "pcm_s16le", &path(&all)]);
        self.ff(&v).await?;
        let n = self.probe(&all).await?;
        let (w, h) = n.size.ok_or("영상 파일이 아닙니다")?;
        let (tw, th) = (w * u.factor, h * u.factor);
        if tw.max(th) > 4096 {
            return Err(format!("결과({tw}x{th})가 너무 큽니다. scale 을 줄이세요"));
        }
        // 한 묶음은 실수로, 한 구간은 바이트로 메모리에 오른다
        let most = TENSOR / (tw * th * 12);
        let window = crate::config::text(r, "window").parse::<i64>().unwrap_or(1).min(if most < 5 { 1 } else { (most - 1) / 4 * 4 + 1 }).max(1);
        let part = (TENSOR / (tw * th * 3) / window * window).max(window);
        let total = ((n.seconds * fps as f64).round() as i64).max(1);
        let parts = (total + part - 1) / part;
        u.clip = Some((fps, window));
        let mut list = String::new();
        for k in 0..parts {
            if parts > 1 {
                (self.emit)(&format!("{}/{parts} 구간\n", k + 1));
            }
            let (from, to) = (self.dir.join(format!("in{k}.avi")), self.dir.join(format!("part{k}.avi")));
            let cut = format!("select='between(n,{},{})',setpts=N/{fps}/TB", k * part, (k + 1) * part - 1);
            self.ff(&["-i", &path(&all), "-an", "-vf", &cut, "-c:v", "mjpeg", "-q:v", "1", "-qmin", "1", "-pix_fmt", "yuvj420p", &path(&from)]).await?;
            self.sd(&upscale_args(p, r, &from, &to, &u)?).await?;
            let _ = std::fs::remove_file(&from);
            list += &format!("file 'part{k}.avi'\n");
        }
        let l = self.dir.join("parts.txt");
        std::fs::write(&l, list).map_err(|e| e.to_string())?;
        self.finish(&l, (n.audio && a["sound"] != "none").then_some(all.as_path()), out, 0).await?;
        Ok(format!("{w}x{h} -> {tw}x{th}, {:.1} s", n.seconds))
    }
}

/// 저장할 자리. 이미 있는 파일은 덮어쓰지 않고 번호를 붙인다.
fn target(root: &Path, want: &str, ext: &str) -> Result<PathBuf, String> {
    let want = if want.is_empty() { format!("generated/{}{ext}", if ext == ".png" { "image" } else { "video" }) } else { want.to_string() };
    let want = if want.to_lowercase().ends_with(ext) { want } else { format!("{want}{ext}") };
    let p = tools::resolve(root, &want)?;
    let stem = p.file_stem().unwrap_or_default().to_string_lossy().into_owned();
    (1..)
        .map(|n| if n == 1 { p.clone() } else { p.with_file_name(format!("{stem}-{n}{ext}")) })
        .find(|p| p.symlink_metadata().is_err())
        .ok_or_else(|| "저장할 이름이 없습니다".into())
}

async fn exec(x: &Run<'_>, program: &Path, args: &[String]) -> Result<(), String> {
    let Run { app, engine, stop, emit, .. } = x;
    let (rx, tx) = std::io::pipe().map_err(|e| e.to_string())?;
    let mut c = tokio::process::Command::new(program);
    c.args(args).current_dir(&x.dir).env("LD_LIBRARY_PATH", engine).env_remove("TETHER_HOME").env_remove("TETHER_SYSTEMD");
    c.stdin(std::process::Stdio::null()).stdout(tx.try_clone().map_err(|e| e.to_string())?).stderr(tx);
    unsafe {
        c.pre_exec(|| if libc::setsid() < 0 { Err(std::io::Error::last_os_error()) } else { Ok(()) });
    }
    let mut child = c.spawn().map_err(|e| format!("이미지 엔진을 실행할 수 없습니다: {e}"))?;
    drop(c);
    let pid = child.id().unwrap_or(0) as i32;
    crate::proc::record(&app.store, pid, "media");
    app.set_media_pid(Some(pid));
    let mut rx = tokio::net::unix::pipe::Receiver::from_owned_fd(rx.into()).map_err(|e| e.to_string())?;
    let step = regex::Regex::new(r"\|\s*(\d+)/(\d+)\s*-\s*[\d.]+\s*(?:s/it|it/s)").map_err(|e| e.to_string())?;
    let (mut line, mut buf, mut tail, mut last) = (vec![], vec![0u8; 8192], std::collections::VecDeque::<String>::new(), String::new());
    let deadline = tokio::time::sleep_until(x.until);
    tokio::pin!(deadline);
    let (mut open, mut note) = (true, None::<String>);
    let status = loop {
        tokio::select! {
            r = rx.read(&mut buf), if open => match r {
                Ok(n) if n > 0 => for b in &buf[..n] {
                    if !matches!(b, b'\n' | b'\r') {
                        if line.len() < 4096 { line.push(*b) }
                        continue;
                    }
                    let s = String::from_utf8_lossy(&line).trim().to_string();
                    line.clear();
                    if let Some(m) = step.captures(&s) {
                        let now = format!("{}/{} 단계\n", &m[1], &m[2]);
                        if now != last {
                            emit(&now);
                            last = now;
                        }
                    } else if !s.is_empty() {
                        tail.push_back(s);
                        if tail.len() > 6 { tail.pop_front(); }
                    }
                },
                _ => open = false,
            },
            s = child.wait(), if !open || note.is_some() => break s.map_err(|e| e.to_string())?,
            _ = stop.cancelled(), if note.is_none() => {
                note = Some(STOPPED.into());
                crate::proc::kill_tree(pid, Duration::from_secs(2)).await;
            }
            _ = &mut deadline, if note.is_none() => {
                note = Some(format!("제한 시간 {}초를 넘어 멈췄습니다", x.limit));
                crate::proc::kill_tree(pid, Duration::from_secs(2)).await;
            }
        }
    };
    app.set_media_pid(None);
    let _ = app.store.remove_process(pid);
    match note {
        Some(n) => Err(n),
        None if status.success() => Ok(()),
        None => Err(format!("이미지 엔진이 실패했습니다 ({status})\n{}", Vec::from(tail).join("\n"))),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lengths_sizes_and_info() {
        let h3 = find("VideoRebirthAI/hyperflow-h3-flash-fl2va").unwrap();
        let wan = find("QuantStack/Wan2.2-TI2V-5B-GGUF").unwrap();
        assert_eq!([frame_count(h3, 2.0), frame_count(h3, 99.0), frame_count(h3, 0.0)], [56, 243, 22]);
        assert_eq!([frame_count(wan, 2.0), frame_count(wan, 0.1)], [49, 5]);
        assert_eq!(fitted(h3, Some((1920, 1080))), (832, 480));
        assert_eq!(fitted(h3, Some((1080, 1920))), (480, 832));
        let i = info("Duration: 00:01:02.50, x\n Stream #0:0: Video: h264 (avc1 / 0x31637661), yuv420p, 1920x1080 [SAR 1:1], 29.97 fps, 30 tbr\n");
        assert_eq!(i, Info { seconds: 62.5, size: Some((1920, 1080)), fps: 29.97, audio: false });
        assert_eq!(info("x: Invalid data").size, None);
    }

    #[test]
    fn presets_are_consistent() {
        let mut ids = std::collections::HashSet::new();
        assert!(PRESETS.iter().all(|p| !p.variants.is_empty()));
        for p in all() {
            assert!(ids.insert(p.id) && !p.tasks.is_empty(), "{}", p.id);
            assert!(p.tasks.iter().all(|t| TASKS.iter().any(|x| x.id == *t)), "{}", p.id);
            assert!(p.size.0 % p.grid == 0 && p.size.1 % p.grid == 0, "{}", p.id);
        }
        for (name, want) in [
            ("unsloth/Z-Image-Turbo-GGUF gguf", Some("leejet/Z-Image-Turbo-GGUF")),
            ("x/y base_model:black-forest-labs/FLUX.1-dev", Some("flux1")),
            ("a/b base_model:OnomaAIResearch/Illustrious-XL-v2.0", Some("sdxl")),
            ("unsloth/Qwen-Image-Edit-2511-GGUF", Some("qwen-image-edit")),
            ("unsloth/FLUX.2-klein-9B-GGUF", Some("flux2-klein-9b")),
            ("QuantStack/Wan2.2-TI2V-5B-GGUF", Some("QuantStack/Wan2.2-TI2V-5B-GGUF")),
            ("acme/other", None),
        ] {
            assert_eq!(guess(name).map(|p| p.id), want, "{name}");
        }
        assert!(TASKS.iter().all(|t| PRESETS.iter().any(|p| p.tasks.contains(&t.id))));
    }
    #[test]
    fn replaced_parts_and_settings_reach_the_engine() {
        let d = std::env::temp_dir().join(new_id("parts"));
        std::fs::create_dir_all(d.join("parts/vae")).unwrap();
        let p = find("sdxl").unwrap();
        let set = |x: Value| {
            let mut m = json!({"model_dir": d.to_str(), "checkpoint": "a.safetensors"});
            x.as_object().unwrap().iter().for_each(|(k, v)| m[k] = v.clone());
            m.as_object().unwrap().clone()
        };
        let j = Job { prompt: "x", size: p.size, loras: Some("/l".into()), ..Default::default() };
        let at = |v: &[String], k: &str| v.iter().rposition(|x| x == k).map(|i| v[i + 1].clone());
        // 비어 있는 부품 폴더는 본체에 든 것을 쓴다는 뜻이다
        let v = args(p, &set(json!({"guidance": 3.5, "negative": "blurry"})), &j);
        assert!(at(&v, "--vae").is_none() && v[0] == "-m");
        assert_eq!([at(&v, "--cfg-scale"), at(&v, "-n"), at(&v, "--lora-model-dir")], [Some("3.5".into()), Some("blurry".into()), Some("/l".into())]);
        std::fs::write(d.join("parts/vae/my.safetensors"), "x").unwrap();
        assert!(at(&args(p, &set(json!({})), &j), "--vae").unwrap().ends_with("parts/vae/my.safetensors"));
        std::fs::remove_dir_all(d.join("parts")).unwrap();
        assert!(at(&args(p, &set(json!({})), &j), "--vae").unwrap().ends_with("/sdxl_vae.safetensors"));
        std::fs::remove_dir_all(d).unwrap();
    }
}
