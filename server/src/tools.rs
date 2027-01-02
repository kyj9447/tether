//! 모델이 쓰는 도구. 파일 도구는 프로젝트 폴더 안으로 제한한다.
use crate::util::*;
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::io::Read;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt};
use std::path::{Component, Path, PathBuf};
use std::time::Duration;
use tokio::io::AsyncReadExt;
use tokio_util::sync::CancellationToken;

const MAX_FILE: u64 = 8 * 1024 * 1024;
const MAX_DIFF: usize = 64 * 1024;
const MAX_STREAM: usize = 256 * 1024;

#[derive(Default)]
pub struct ToolResult {
    pub ok: bool,
    pub exit_code: Option<i32>,
    pub output: String,
    pub truncated: bool,
    pub diff: Option<String>,
    /// 만든 이미지·영상: {path, kind}
    pub files: Vec<Value>,
}
impl ToolResult {
    pub fn fail(m: impl Into<String>) -> Self {
        Self { ok: false, exit_code: None, output: m.into(), ..Default::default() }
    }
    pub fn done(output: String, truncated: bool) -> Self {
        Self { ok: true, output, truncated, ..Default::default() }
    }
}

/// 이 세션에서 지금 쓸 수 있는 추가 도구
#[derive(Default)]
pub struct Extras {
    /// 이미지를 볼 수 있는 모델인가
    pub view: bool,
    /// 작업마다 쓸 수 있는 모델
    pub media: Vec<crate::media::Ready>,
    /// 셸에서 ffmpeg 을 쓸 수 있는가
    pub ffmpeg: bool,
    /// 서브에이전트로 부를 수 있는 프로파일: (별명, thinking 목록)
    pub agents: Option<Vec<(String, Vec<String>)>>,
}

pub fn definitions(x: &Extras) -> Vec<Value> {
    let d = |name: &str, desc: &str, props: Value, req: &[&str]| {
        json!({"type": "function", "name": name, "description": desc, "strict": false,
               "parameters": {"type": "object", "properties": props, "required": req, "additionalProperties": false}})
    };
    let s = |d: &str| json!({"type": "string", "description": d});
    let i = |d: &str| json!({"type": "integer", "description": d});
    let mut v = vec![
        d(
            "read_file",
            "Read a UTF-8 text file in the project. Lines are returned without numbers.",
            json!({"path": s("Path relative to the project root"), "offset": i("1-based first line (default 1)"), "limit": i("Maximum number of lines (default 2000)")}),
            &["path"],
        ),
        d(
            "list_files",
            "List files and directories. Directories end with '/'. Files ignored by .gitignore are skipped.",
            json!({"path": s("Directory relative to the project root (default '.')"), "depth": i("Recursion depth 1-10 (default 2)")}),
            &[],
        ),
        d(
            "search",
            "Search file contents with a regular expression. Returns path:line: text.",
            json!({"pattern": s("Rust regular expression"), "path": s("File or directory (default '.')"), "glob": s("Only files whose path matches this glob, e.g. *.rs")}),
            &["pattern"],
        ),
        d(
            "write_file",
            "Create or overwrite a text file in the project. Parent directories are created.",
            json!({"path": s("Path relative to the project root"), "content": s("Full new content")}),
            &["path", "content"],
        ),
        d(
            "edit_file",
            "Replace an exact string in a file. old_string must occur exactly once unless replace_all is true.",
            json!({"path": s("Path relative to the project root"), "old_string": s("Exact text to replace"), "new_string": s("Replacement text"), "replace_all": {"type": "boolean"}}),
            &["path", "old_string", "new_string"],
        ),
        d(
            "shell",
            "Run a shell command in the project root and return combined stdout and stderr. No stdin or terminal. Writing outside the project is blocked; use $TMPDIR for temporary files.",
            json!({"command": s("Command line"), "timeout_s": i("Timeout in seconds (default 600, max 86400)")}),
            &["command"],
        ),
    ];
    media(&x.media, &mut v, &d);
    if x.ffmpeg {
        if let Some(t) = v.iter_mut().find(|t| t["name"] == "shell") {
            t["description"] = json!(format!("{} `ffmpeg` is available for cutting, joining, converting and adding sound to media files.", t["description"].as_str().unwrap_or("")));
        }
    }
    if x.view {
        v.push(d(
            "view_image",
            "Look at an image file in the project, or at one frame of a video file. The image is attached to the conversation.",
            json!({"path": s("Path relative to the project root")}),
            &["path"],
        ));
    }
    if let Some(a) = &x.agents {
        let list = a.iter().map(|(n, t)| format!("{n:?} (thinking: {})", t.join(", "))).collect::<Vec<_>>().join("; ");
        v.push(d("subagent", "Delegate a self-contained task to another agent that works in the same project with its own context, and get its final report. Use it for large investigations or for work better suited to another profile. It cannot see this conversation, so include everything it needs.",
          json!({"task": s("Complete instructions for the subagent, including what to report back"),
                 "profile": {"type": "string", "enum": a.iter().map(|x| &x.0).collect::<Vec<_>>(), "description": format!("Profile to run it with (default: same as this session). Available: {list}")},
                 "thinking": s("Thinking level allowed by that profile (default: its default)")}), &["task"]));
    }
    v
}

/// 이미지·영상 도구. 쓸 모델이 있는 작업만 보인다.
type Define<'a> = &'a dyn Fn(&str, &str, Value, &[&str]) -> Value;
fn media(all: &[crate::media::Ready], v: &mut Vec<Value>, d: Define) {
    let s = |d: &str| json!({"type": "string", "description": d});
    let n = |d: &str| json!({"type": "number", "description": d});
    for t in &crate::media::TASKS {
        let fit: Vec<_> = all.iter().filter(|m| m.task == t.id).collect();
        let Some(first) = fit.first() else { continue };
        let long = fit.iter().map(|m| m.preset.max_s).fold(0.0, f64::max);
        let sound = fit.iter().any(|m| m.preset.sound);
        let video = !matches!(t.id, "image" | "edit" | "upscale");
        let mut p = json!({
            "path": s(&format!("Output path inside the project, ending in {} (default: a new file under generated/)", if video { ".mp4" } else { ".png" })),
            "seed": {"type": "integer", "description": "Random seed for a reproducible result"},
            "model": {"type": "string", "enum": fit.iter().map(|m| &m.alias).collect::<Vec<_>>(), "description": format!("Model to use (default: {})", first.alias)},
        });
        if !t.id.ends_with("upscale") {
            for k in ["width", "height"] {
                p[k] = json!({"type": "integer", "description": format!("{k} in pixels, 256-2048 (default: fits the source or the model)")});
            }
        } else {
            p["scale"] = json!({"type": "integer", "enum": [2, 3, 4], "description": "Enlargement factor"});
        }
        let refs = |d: &str| json!({"type": "array", "items": {"type": "string"}, "minItems": 1, "maxItems": 4, "description": d});
        let (text, need): (String, &[&str]) = match t.id {
            "image" => {
                p["prompt"] = s("Detailed description of the image");
                ("Create a new image from a text description and save it in the project as PNG. The user sees the result. Describe the picture in detail, in English.".into(), &["prompt"])
            }
            "edit" => {
                p["prompt"] = s("What to change, in English");
                p["images"] = refs("Project paths of the source images");
                ("Edit or combine existing images following an instruction and save the result as a new PNG.".into(), &["prompt", "images"])
            }
            "upscale" => {
                p["image"] = s("Project path of the image");
                ("Enlarge an image and sharpen its details without changing the content. Saves a new PNG.".into(), &["image"])
            }
            "video" => {
                p["prompt"] = s(if sound { "Detailed description of the scene, motion and sound, in English. Put spoken lines in quotes and say who speaks them and in which language" } else { "Detailed description of the scene and motion, in English" });
                p["image"] = s("Project path of the first frame (optional)");
                if sound {
                    p["last_image"] = s("Project path of the last frame (optional, needs image)");
                    p["sound"] = json!({"type": "string", "enum": ["new", "none"], "description": "none makes a silent video"});
                }
                p["seconds"] = n(&format!("Length, up to {long}"));
                (format!("Create a short video{} from a text description, optionally starting from an image. This takes several minutes.", if sound { " with sound, music or speech" } else { " (no sound)" }), &["prompt"])
            }
            "v2v" => {
                let each = |f: fn(&crate::media::Preset) -> &'static str| fit.iter().map(|m| format!("{}: {}", m.alias, f(m.preset))).collect::<Vec<_>>().join(". ");
                p["prompt"] = s(&format!("In English. What to write depends on the model. {}", each(|m| m.edits.2)));
                p["model"]["description"] = json!(format!("Pick the one that fits the change (default: {}). {}", first.alias, each(|m| m.edits.1)));
                p["video"] = s("Project path of the source video");
                let outlined: Vec<&str> = fit.iter().filter(|m| !m.preset.sound).map(|m| m.alias.as_str()).collect();
                if !outlined.is_empty() {
                    p["scene"] = s(&format!("Required for {}. What the source video shows: every subject, the place and the colors, in English. Look at the video with view_image first; do not guess from the file name", outlined.join(", ")));
                }
                p["images"] = refs("Project paths of reference images for a character, object or style (optional)");
                p["start"] = n("Start position in the source, in seconds (default 0)");
                p["seconds"] = n(&format!("Length to process, up to {long}"));
                p["sound"] = json!({"type": "string", "enum": if sound { vec!["original", "new", "none"] } else { vec!["original", "none"] }, "description": "Soundtrack of the result (default original)"});
                ("Change an existing video, following its motion. See model for what is possible. Saves a new video. Process long videos in parts and join them. This takes several minutes.".into(), if outlined.len() == fit.len() { &["prompt", "video", "scene"] } else { &["prompt", "video"] })
            }
            "talk" => {
                p["prompt"] = s("Who is speaking or singing and how, in English");
                p["image"] = s("Project path of a picture of the speaker");
                p["audio"] = s("Project path of the speech or song, audio or video file");
                p["start"] = n("Start position in the audio, in seconds (default 0)");
                p["seconds"] = n(&format!("Length, up to {long}"));
                ("Make the person in a picture speak or sing an existing audio recording. Saves a video with that audio. This takes many minutes.".into(), &["prompt", "image", "audio"])
            }
            _ => {
                p["video"] = s("Project path of the video");
                p["start"] = n("Start position, in seconds (default 0)");
                p["seconds"] = n(&format!("Length to process, up to {long} (default: all)"));
                p["sound"] = json!({"type": "string", "enum": ["original", "none"]});
                ("Enlarge a video and sharpen its details, keeping its sound. Slow: several seconds per frame for large results.".into(), &["video"])
            }
        };
        v.push(d(t.tool, &text, p, need));
    }
}

/// 승인이 필요한 정책인가
pub fn needs_approval(policy: &str, tool: &str) -> bool {
    match policy {
        "full" => false,
        "auto_edit" => tool == "shell",
        _ => matches!(tool, "shell" | "write_file" | "edit_file") || crate::media::task_of(tool).is_some(),
    }
}

pub fn summary(name: &str, a: &Value) -> String {
    let p = a["path"].as_str().unwrap_or(".");
    let one = |s: &str| {
        let l = s.trim().replace('\n', " ⏎ ");
        if l.chars().count() > 160 {
            format!("{}…", l.chars().take(160).collect::<String>())
        } else {
            l
        }
    };
    match name {
        "read_file" => format!("파일 읽기: {}", one(p)),
        "list_files" => format!("목록 보기: {}", one(p)),
        "search" => format!("검색: {}", one(a["pattern"].as_str().unwrap_or(""))),
        "write_file" => format!("파일 쓰기: {}", one(p)),
        "edit_file" => format!("파일 편집: {}", one(p)),
        "generate_image" => format!("이미지 만들기: {}", one(a["prompt"].as_str().unwrap_or(""))),
        "edit_image" => format!("이미지 고치기: {}", one(a["prompt"].as_str().unwrap_or(""))),
        "generate_video" => format!("영상 만들기: {}", one(a["prompt"].as_str().unwrap_or(""))),
        "edit_video" => format!("영상 고치기: {}", one(a["prompt"].as_str().unwrap_or(""))),
        "talking_video" => format!("음성 영상 만들기: {}", one(a["prompt"].as_str().unwrap_or(""))),
        "upscale_image" => format!("이미지 키우기: {}", one(a["image"].as_str().unwrap_or(""))),
        "upscale_video" => format!("영상 키우기: {}", one(a["video"].as_str().unwrap_or(""))),
        "view_image" => format!("이미지 보기: {}", one(p)),
        "subagent" => {
            format!("서브에이전트{}: {}", a["profile"].as_str().map(|p| format!(" ({})", one(p))).unwrap_or_default(), one(a["task"].as_str().unwrap_or("")))
        }
        "shell" => format!("명령 실행: {}", one(a["command"].as_str().unwrap_or(""))),
        _ => format!("알 수 없는 도구: {}", one(name)),
    }
}

/// 심볼릭 링크를 모두 푼 실제 경로를 돌려준다. 프로젝트 밖이면 거부한다.
/// 아직 없는 파일은 존재하는 가장 가까운 상위 폴더를 기준으로 확인한다.
pub fn resolve(root: &Path, p: &str) -> Result<PathBuf, String> {
    let outside = || "워크스페이스 폴더 밖의 경로는 쓸 수 없습니다".to_string();
    if p.contains('\0') {
        return Err("경로가 잘못됐습니다".into());
    }
    let root = root.canonicalize().map_err(|_| "워크스페이스 폴더를 찾을 수 없습니다".to_string())?;
    let full = root.join(p);
    let mut cur = full.as_path();
    let mut rest: Vec<std::ffi::OsString> = vec![];
    loop {
        match cur.canonicalize() {
            Ok(real) => {
                let mut out = real;
                if !out.starts_with(&root) {
                    return Err(outside());
                }
                if !rest.is_empty() && !out.is_dir() {
                    return Err("상위 경로가 폴더가 아닙니다".into());
                }
                out.extend(rest.iter().rev());
                return Ok(out);
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                // 대상이 없는 심볼릭 링크는 어디를 가리키든 쓰지 않는다
                if cur.symlink_metadata().is_ok() {
                    return Err("대상이 없는 심볼릭 링크입니다".into());
                }
                match cur.components().next_back() {
                    Some(Component::Normal(n)) => rest.push(n.to_os_string()),
                    _ => return Err(outside()),
                }
                cur = cur.parent().ok_or_else(outside)?;
            }
            Err(e) => return Err(format!("경로를 확인할 수 없습니다: {}", e.kind())),
        }
    }
}

fn read_text(path: &Path) -> Result<String, String> {
    // FIFO 나 장치 파일에서 멈추지 않도록 O_NONBLOCK 으로 열고 종류를 확인한다
    let f = std::fs::OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(path).map_err(|e| match e.kind() {
        std::io::ErrorKind::NotFound => "파일이 없습니다".to_string(),
        std::io::ErrorKind::PermissionDenied => "읽을 권한이 없습니다".to_string(),
        _ => format!("파일을 열 수 없습니다: {e}"),
    })?;
    let m = f.metadata().map_err(|e| e.to_string())?;
    if !m.is_file() {
        return Err("일반 파일이 아닙니다".into());
    }
    if m.len() > MAX_FILE {
        return Err(format!("파일이 너무 큽니다 ({} 바이트, 최대 {MAX_FILE})", m.len()));
    }
    let mut b = vec![];
    f.take(MAX_FILE + 1).read_to_end(&mut b).map_err(|e| e.to_string())?;
    if b.len() as u64 > MAX_FILE {
        return Err("파일이 너무 큽니다".into());
    }
    String::from_utf8(b).map_err(|_| "UTF-8 텍스트 파일이 아닙니다".into())
}

fn make_diff(rel: &str, old: &str, new: &str) -> String {
    let d = similar::TextDiff::configure()
        .timeout(Duration::from_secs(2))
        .diff_lines(old, new)
        .unified_diff()
        .context_radius(3)
        .header(&format!("a/{rel}"), &format!("b/{rel}"))
        .to_string();
    if d.len() > MAX_DIFF {
        format!("{}\n…(diff 생략)\n", clip(&d, MAX_DIFF))
    } else {
        d
    }
}

/// 쓰기·편집의 결과 내용을 계산한다. (실제 경로, 새 내용, diff)
fn plan_write(root: &Path, name: &str, a: &Value) -> Result<(PathBuf, String, String), String> {
    let rel = a["path"].as_str().filter(|s| !s.is_empty()).ok_or("path 가 필요합니다")?;
    let path = resolve(root, rel)?;
    if name == "write_file" {
        let content = a["content"].as_str().ok_or("content 가 필요합니다")?;
        if content.len() as u64 > MAX_FILE {
            return Err("내용이 너무 큽니다".into());
        }
        let old = if path.exists() {
            if !path.is_file() {
                return Err("일반 파일이 아닙니다".into());
            }
            read_text(&path).unwrap_or_default()
        } else {
            String::new()
        };
        let d = make_diff(rel, &old, content);
        return Ok((path, content.to_string(), d));
    }
    let old = read_text(&path)?;
    let (from, to) = (a["old_string"].as_str().ok_or("old_string 이 필요합니다")?, a["new_string"].as_str().ok_or("new_string 이 필요합니다")?);
    if from.is_empty() {
        return Err("old_string 이 비어 있습니다".into());
    }
    if from == to {
        return Err("old_string 과 new_string 이 같습니다".into());
    }
    let n = old.matches(from).count();
    let new = match n {
        0 => return Err("old_string 을 찾을 수 없습니다. 파일을 다시 읽고 정확히 같은 문자열을 쓰세요".into()),
        1 => old.replacen(from, to, 1),
        _ if a["replace_all"] == true => old.replace(from, to),
        _ => return Err(format!("old_string 이 {n}번 나옵니다. 앞뒤를 더 포함하거나 replace_all 을 쓰세요")),
    };
    let d = make_diff(rel, &old, &new);
    Ok((path, new, d))
}

/// 승인 화면에 보여 줄 diff
pub fn preview_diff(root: &Path, name: &str, a: &Value) -> Option<String> {
    matches!(name, "write_file" | "edit_file").then(|| plan_write(root, name, a).ok().map(|x| x.2)).flatten()
}

fn write(root: &Path, name: &str, a: &Value) -> Result<ToolResult, String> {
    let (path, content, diff) = plan_write(root, name, a)?;
    let mode = std::fs::metadata(&path).map(|m| m.mode() & 0o777).ok();
    if let Some(d) = path.parent() {
        std::fs::create_dir_all(d).map_err(|e| format!("폴더를 만들 수 없습니다: {e}"))?;
        // 만드는 사이 링크로 바뀌지 않았는지 다시 확인
        let root = root.canonicalize().map_err(|e| e.to_string())?;
        if !d.canonicalize().is_ok_and(|c| c.starts_with(&root) && c == d) {
            return Err("워크스페이스 폴더 밖의 경로는 쓸 수 없습니다".into());
        }
    }
    // 데몬의 umask 는 0077 이므로 새 파일 권한을 명시한다
    atomic_write(&path, content.as_bytes(), mode.unwrap_or(0o644)).map_err(|e| format!("파일을 쓸 수 없습니다: {e}"))?;
    let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(mode.unwrap_or(0o644)));
    let mut r = ToolResult::done(format!("저장했습니다: {} ({} 바이트)", a["path"].as_str().unwrap_or(""), content.len()), false);
    r.diff = Some(diff);
    Ok(r)
}

fn read_file(root: &Path, a: &Value, cap: usize) -> Result<ToolResult, String> {
    let t = read_text(&resolve(root, a["path"].as_str().ok_or("path 가 필요합니다")?)?)?;
    let off = a["offset"].as_u64().unwrap_or(1).max(1) as usize;
    let lim = a["limit"].as_u64().unwrap_or(2000).clamp(1, 100_000) as usize;
    let total = t.lines().count();
    let (mut out, mut n, mut cut) = (String::new(), 0, false);
    for l in t.split_inclusive('\n').skip(off - 1).take(lim) {
        if out.len() + l.len() > cap {
            if n == 0 {
                out.push_str(clip(l, cap));
                n = 1;
            }
            cut = true;
            break;
        }
        out.push_str(l);
        n += 1;
    }
    let end = off - 1 + n;
    let more = end < total || cut;
    if more {
        if !out.ends_with('\n') {
            out.push('\n');
        }
        out.push_str(&format!("(전체 {total}줄 중 {off}~{end}줄. 이어 읽으려면 offset={})", end + 1));
    } else if out.is_empty() {
        out = if total == 0 { "(빈 파일)".into() } else { format!("(offset 이 파일 끝을 넘습니다. 전체 {total}줄)") };
    }
    Ok(ToolResult::done(out, more))
}

fn walker(dir: &Path) -> ignore::WalkBuilder {
    let mut w = ignore::WalkBuilder::new(dir);
    w.hidden(false).follow_links(false).require_git(false).filter_entry(|e| e.file_name() != ".git");
    w
}

fn list_files(root: &Path, a: &Value, cap: usize, stop: &CancellationToken) -> Result<ToolResult, String> {
    let dir = resolve(root, a["path"].as_str().filter(|s| !s.is_empty()).unwrap_or("."))?;
    if !dir.is_dir() {
        return Err("폴더가 아닙니다".into());
    }
    let root = root.canonicalize().map_err(|e| e.to_string())?;
    let depth = a["depth"].as_u64().unwrap_or(2).clamp(1, 10) as usize;
    let (mut out, mut cut) = (String::new(), false);
    for e in walker(&dir).max_depth(Some(depth)).sort_by_file_name(|a, b| a.cmp(b)).build().flatten() {
        if e.depth() == 0 {
            continue;
        }
        if stop.is_cancelled() {
            return Err("중단됨".into());
        }
        let rel = e.path().strip_prefix(&root).unwrap_or(e.path()).to_string_lossy();
        let end = match e.file_type() {
            Some(t) if t.is_dir() => "/",
            Some(t) if t.is_symlink() => "@",
            _ => "",
        };
        if out.len() + rel.len() + 2 > cap {
            cut = true;
            break;
        }
        out.push_str(&format!("{rel}{end}\n"));
    }
    if cut {
        out.push_str("(목록이 길어 줄였습니다. 하위 폴더를 지정하세요)");
    } else if out.is_empty() {
        out = "(비어 있음)".into();
    }
    Ok(ToolResult::done(out, cut))
}

fn search(root: &Path, a: &Value, cap: usize, stop: &CancellationToken) -> Result<ToolResult, String> {
    let re = regex::RegexBuilder::new(a["pattern"].as_str().ok_or("pattern 이 필요합니다")?)
        .size_limit(4 << 20)
        .build()
        .map_err(|e| format!("정규식이 잘못됐습니다: {e}"))?;
    let base = resolve(root, a["path"].as_str().filter(|s| !s.is_empty()).unwrap_or("."))?;
    let root = root.canonicalize().map_err(|e| e.to_string())?;
    let mut w = walker(&base);
    if let Some(g) = a["glob"].as_str().filter(|s| !s.is_empty()) {
        let mut o = ignore::overrides::OverrideBuilder::new(&root);
        o.add(g).map_err(|e| format!("glob 이 잘못됐습니다: {e}"))?;
        w.overrides(o.build().map_err(|e| e.to_string())?);
    }
    let (mut out, mut cut, mut n) = (String::new(), false, 0);
    'files: for e in w.sort_by_file_name(|a, b| a.cmp(b)).build().flatten() {
        if stop.is_cancelled() {
            return Err("중단됨".into());
        }
        if !e.file_type().is_some_and(|t| t.is_file()) {
            continue;
        }
        let Ok(t) = read_text(e.path()) else { continue };
        let rel = e.path().strip_prefix(&root).unwrap_or(e.path()).to_string_lossy();
        for (i, l) in t.lines().enumerate() {
            if re.is_match(l) {
                let s = format!("{rel}:{}: {}\n", i + 1, clip(l, 400));
                if out.len() + s.len() > cap || n >= 500 {
                    cut = true;
                    break 'files;
                }
                out.push_str(&s);
                n += 1;
            }
        }
    }
    if cut {
        out.push_str("(결과가 많아 줄였습니다)");
    } else if n == 0 {
        out = "(일치하는 내용 없음)".into();
    }
    Ok(ToolResult::done(out, cut))
}

/// 앞부분과 뒷부분만 보관하는 출력 버퍼
struct OutBuf {
    cap: usize,
    head: Vec<u8>,
    tail: VecDeque<u8>,
    total: usize,
}
impl OutBuf {
    fn push(&mut self, b: &[u8]) {
        self.total += b.len();
        let n = (self.cap / 2 - self.head.len()).min(b.len());
        self.head.extend_from_slice(&b[..n]);
        self.tail.extend(&b[n..]);
        let over = self.tail.len().saturating_sub(self.cap / 2);
        self.tail.drain(..over);
    }
    fn finish(self) -> (String, bool) {
        let kept = self.head.len() + self.tail.len();
        let tail: Vec<u8> = self.tail.into();
        if kept == self.total {
            return (String::from_utf8_lossy(&[self.head, tail].concat()).into_owned(), false);
        }
        (format!("{}\n…({} 바이트 생략)…\n{}", String::from_utf8_lossy(&self.head), self.total - kept, String::from_utf8_lossy(&tail)), true)
    }
}

/// 문자 중간에서 잘린 바이트를 다음 조각으로 넘긴다
fn take_utf8(pending: &mut Vec<u8>) -> String {
    let keep = match std::str::from_utf8(pending) {
        Err(e) if e.error_len().is_none() => pending.len() - e.valid_up_to(),
        _ => 0,
    };
    let rest = pending.split_off(pending.len() - keep);
    let s = String::from_utf8_lossy(pending).into_owned();
    *pending = rest;
    s
}

async fn shell(ctx: &Ctx<'_>, a: &Value) -> Result<ToolResult, String> {
    let cmd = a["command"].as_str().filter(|s| !s.trim().is_empty()).ok_or("command 가 필요합니다")?;
    if cmd.contains('\0') {
        return Err("명령이 잘못됐습니다".into());
    }
    let limit = Duration::from_secs(a["timeout_s"].as_u64().unwrap_or(600).clamp(1, 86400));
    // stdout 과 stderr 를 한 파이프로 받아 순서를 지킨다
    let (rx, tx) = std::io::pipe().map_err(|e| e.to_string())?;
    // systemd 로 뜬 데몬의 PATH 에는 사용자가 추가한 경로가 없으므로 로그인 셸로 실행한다
    let (sh, flag) = if Path::new("/bin/bash").exists() { ("/bin/bash", "-lc") } else { ("/bin/sh", "-c") };
    let mut c = tokio::process::Command::new(sh);
    c.arg(flag)
        // 영상 모델과 함께 받은 ffmpeg 을 쓸 수 있게 한다. 사용자가 설치한 것이 먼저다
        .arg(format!("PATH=\"$PATH:$TETHER_TOOLS\"\n{cmd}"))
        .env("TETHER_TOOLS", crate::engine::tools(ctx.paths))
        .current_dir(ctx.root)
        .env("TERM", "dumb")
        .env("PAGER", "cat")
        .env("GIT_PAGER", "cat")
        .env("GIT_TERMINAL_PROMPT", "0")
        .env_remove("TETHER_HOME")
        .env_remove("TETHER_SYSTEMD")
        .env_remove("TETHER_TEST_ADAPTERS")
        .stdin(std::process::Stdio::null())
        .stdout(tx.try_clone().map_err(|e| e.to_string())?)
        .stderr(tx);
    unsafe {
        c.pre_exec(|| {
            libc::umask(0o022);
            if libc::setsid() < 0 {
                Err(std::io::Error::last_os_error())
            } else {
                Ok(())
            }
        });
    }
    ctx.sandbox()?.apply(&mut c)?;
    let mut child = c.spawn().map_err(|e| format!("명령을 시작할 수 없습니다: {e}"))?;
    drop(c); // 부모 쪽 쓰기 끝을 닫는다
    let pid = child.id().map(|p| p as i32).ok_or("명령이 바로 끝났습니다")?;
    crate::proc::record(ctx.store, pid, "shell");
    let mut rx = tokio::net::unix::pipe::Receiver::from_owned_fd(rx.into()).map_err(|e| e.to_string())?;

    let mut buf = OutBuf { cap: ctx.cap, head: vec![], tail: VecDeque::new(), total: 0 };
    let (mut chunk, mut pending, mut streamed) = (vec![0u8; 16384], Vec::<u8>::new(), 0usize);
    let mut tick = tokio::time::interval(Duration::from_millis(80));
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let deadline = tokio::time::sleep(limit);
    tokio::pin!(deadline);
    let (mut open, mut status, mut note) = (true, None, None);
    let mut drain_until: Option<tokio::time::Instant> = None;
    loop {
        tokio::select! {
            r = rx.read(&mut chunk), if open => match r {
                Ok(n) if n > 0 => {
                    buf.push(&chunk[..n]);
                    if streamed < MAX_STREAM {
                        pending.extend_from_slice(&chunk[..n]);
                    }
                    // 출력이 쏟아져도 이벤트 하나가 지나치게 커지지 않게 한다
                    if pending.len() >= 32768 {
                        let s = take_utf8(&mut pending);
                        streamed += s.len();
                        (ctx.emit)(&s);
                    }
                }
                _ => open = false,
            },
            s = child.wait(), if status.is_none() => {
                status = Some(s.map_err(|e| e.to_string())?);
                // 백그라운드로 남긴 자식이 파이프를 쥐고 있을 수 있으므로 잠깐만 더 읽는다
                drain_until = Some(tokio::time::Instant::now() + Duration::from_millis(300));
            }
            _ = tick.tick() => {
                if !pending.is_empty() {
                    let s = take_utf8(&mut pending);
                    streamed += s.len();
                    if !s.is_empty() {
                        (ctx.emit)(&s);
                    }
                    if streamed >= MAX_STREAM {
                        pending.clear();
                        (ctx.emit)("\n…(실시간 출력 생략)…\n");
                    }
                }
            }
            _ = ctx.stop.cancelled(), if status.is_none() && note.is_none() => {
                note = Some("사용자가 중단했습니다".to_string());
                crate::proc::kill_tree(pid, Duration::from_secs(2)).await;
            }
            _ = &mut deadline, if status.is_none() && note.is_none() => {
                note = Some(format!("제한 시간 {}초를 넘어 종료했습니다", limit.as_secs()));
                crate::proc::kill_tree(pid, Duration::from_secs(2)).await;
            }
        }
        if status.is_some() && (!open || drain_until.is_some_and(|d| tokio::time::Instant::now() >= d)) {
            break;
        }
    }
    let _ = ctx.store.remove_process(pid);
    if !pending.is_empty() && streamed < MAX_STREAM {
        (ctx.emit)(&String::from_utf8_lossy(&pending));
    }
    use std::os::unix::process::ExitStatusExt;
    let st = status.ok_or("상태를 알 수 없습니다")?;
    let code = st.code().or(st.signal().map(|s| 128 + s));
    let (mut output, truncated) = buf.finish();
    let ok = note.is_none() && st.success();
    if let Some(n) = note {
        output.push_str(&format!("\n({n})"));
    }
    Ok(ToolResult { ok, exit_code: code, output, truncated, ..Default::default() })
}

pub struct Ctx<'a> {
    pub root: &'a Path,
    pub store: &'a crate::store::Store,
    pub stop: &'a CancellationToken,
    /// 모델에 돌려줄 출력의 최대 바이트
    pub cap: usize,
    pub emit: &'a (dyn Fn(&str) + Send + Sync),
    pub paths: &'a Paths,
    /// 임시 폴더를 나누는 기준
    pub thread: &'a str,
    /// 워크스페이스 밖에서 명령이 쓸 수 있는 폴더
    pub extra: &'a [String],
    /// 사용자 서비스 접근
    pub services: bool,
}
impl Ctx<'_> {
    fn sandbox(&self) -> Result<crate::sandbox::Sandbox, String> {
        crate::sandbox::Sandbox::new(self.paths, self.root, self.thread, self.extra, self.services)
    }
}

pub async fn execute(ctx: &Ctx<'_>, name: &str, args: &Value) -> ToolResult {
    let r = if name == "shell" {
        shell(ctx, args).await
    } else {
        let (root, name, args, cap, stop) = (ctx.root.to_path_buf(), name.to_string(), args.clone(), ctx.cap, ctx.stop.clone());
        tokio::task::spawn_blocking(move || match name.as_str() {
            "read_file" => read_file(&root, &args, cap),
            "list_files" => list_files(&root, &args, cap, &stop),
            "search" => search(&root, &args, cap, &stop),
            "write_file" | "edit_file" => write(&root, &name, &args),
            _ => Err(format!("없는 도구입니다: {name}")),
        })
        .await
        .unwrap_or_else(|_| Err("도구 실행 중 내부 오류".into()))
    };
    r.unwrap_or_else(ToolResult::fail)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    fn dir() -> PathBuf {
        let d = std::env::temp_dir().join(format!("tether-t-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(d.join("p/sub")).unwrap();
        d
    }

    #[test]
    fn path_escape_is_rejected() {
        let d = dir();
        let p = d.join("p");
        std::fs::write(d.join("secret"), "비밀").unwrap();
        std::fs::write(p.join("ok.txt"), "ok").unwrap();
        symlink("../secret", p.join("rel")).unwrap();
        symlink(d.join("secret"), p.join("abs")).unwrap();
        symlink(&d, p.join("up")).unwrap();
        symlink("../new-outside", p.join("dangling")).unwrap();
        symlink("rel", p.join("chain")).unwrap();
        symlink("ok.txt", p.join("inside")).unwrap();
        for x in [
            "../secret",
            "rel",
            "abs",
            "chain",
            "up/secret",
            "up/new",
            "up/x/y",
            "dangling",
            "/etc/passwd",
            "sub/../../secret",
            "nodir/../../secret",
            "none/../ok.txt",
        ] {
            assert!(resolve(&p, x).is_err(), "{x} 가 허용됨");
            let r = write(&p, "write_file", &json!({"path": x, "content": "침입"}));
            assert!(r.is_err(), "{x} 쓰기가 허용됨");
        }
        assert_eq!(std::fs::read_to_string(d.join("secret")).unwrap(), "비밀");
        assert!(!d.join("new-outside").exists() && !d.join("new").exists());
        for x in ["ok.txt", "inside", "sub/new/file", "./sub/../ok.txt"] {
            assert!(resolve(&p, x).is_ok(), "{x} 가 거부됨");
        }
        let abs = p.canonicalize().unwrap().join("ok.txt");
        assert!(resolve(&p, abs.to_str().unwrap()).is_ok());
        let r = search(&p, &json!({"pattern": "비밀"}), 9999, &CancellationToken::new()).unwrap();
        assert!(r.output.contains("없음"), "검색이 링크를 따라감: {}", r.output);
        std::fs::remove_dir_all(d).unwrap();
    }

    #[test]
    fn edit_and_diff() {
        let d = dir();
        let p = d.join("p");
        let w = |n: &str, a: Value| write(&p, n, &a);
        let r = w("write_file", json!({"path":"n/a.sh","content":"a\nb\na\n"})).unwrap();
        assert!(r.diff.unwrap().contains("+b"));
        std::fs::set_permissions(p.join("n/a.sh"), std::fs::Permissions::from_mode(0o755)).unwrap();
        assert!(w("edit_file", json!({"path":"n/a.sh","old_string":"a","new_string":"c"})).is_err());
        let r = w("edit_file", json!({"path":"n/a.sh","old_string":"b","new_string":"B"})).unwrap();
        let df = r.diff.unwrap();
        assert!(df.contains("-b") && df.contains("+B"));
        assert_eq!(std::fs::metadata(p.join("n/a.sh")).unwrap().mode() & 0o777, 0o755);
        w("edit_file", json!({"path":"n/a.sh","old_string":"a","new_string":"c","replace_all":true})).unwrap();
        assert_eq!(std::fs::read_to_string(p.join("n/a.sh")).unwrap(), "c\nB\nc\n");
        let r = read_file(&p, &json!({"path":"n/a.sh","offset":2,"limit":1}), 1000).unwrap();
        assert!(r.output.starts_with("B\n") && r.truncated);
        std::fs::remove_dir_all(d).unwrap();
    }

    #[test]
    fn output_buffer_keeps_ends() {
        let mut b = OutBuf { cap: 10, head: vec![], tail: VecDeque::new(), total: 0 };
        for i in 0..100u8 {
            b.push(&[b'0' + i % 10]);
        }
        let (s, t) = b.finish();
        assert!(t && s.starts_with("01234") && s.ends_with("56789"), "{s}");
        let mut p = "가나".as_bytes()[..4].to_vec();
        assert_eq!(take_utf8(&mut p), "가");
        assert_eq!(p.len(), 1);
    }
}
