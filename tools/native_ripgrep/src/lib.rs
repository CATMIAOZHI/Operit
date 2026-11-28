use globset::{Glob, GlobSet, GlobSetBuilder};
use grep_matcher::Matcher;
use grep_regex::{RegexMatcher, RegexMatcherBuilder};
use ignore::WalkBuilder;
use jni::objects::{JClass, JObjectArray, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE};
use jni::JNIEnv;
use serde::Serialize;
use std::cmp::min;
use std::collections::VecDeque;
use std::fs::File;
use std::io::{self, BufRead, BufReader};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SearchResponse {
    success: bool,
    error: String,
    files_searched: usize,
    /// Files and folders under the searched folder that could not be read and were passed over.
    skipped_paths: usize,
    /// A few of those, each with why, so the caller can look at them another way.
    skipped_examples: Vec<String>,
    /// The search ran out of time and stopped; what it found so far is returned.
    timed_out: bool,
    /// Files holding a line longer than `MAX_LINE_BYTES`; only the start of such a line was searched.
    long_line_files: usize,
    /// A few of those files.
    long_line_examples: Vec<String>,
    blocks: Vec<SearchBlock>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SearchBlock {
    file_path: String,
    first_match_line: usize,
    line_content: String,
    match_context: String,
    match_count: usize,
}

struct SearchOptions {
    path: PathBuf,
    patterns: Vec<String>,
    file_pattern: String,
    case_insensitive: bool,
    context_lines: usize,
    max_results: usize,
}

#[no_mangle]
pub extern "system" fn Java_com_ai_assistance_operit_util_ripgrep_NativeRipgrep_searchJson(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    patterns: JObjectArray,
    file_pattern: JString,
    case_insensitive: jboolean,
    _literal: jboolean,
    context_lines: jint,
    max_results: jint,
) -> jstring {
    let result = read_options(
        &mut env,
        path,
        patterns,
        file_pattern,
        case_insensitive != JNI_FALSE,
        context_lines,
        max_results,
    )
    .and_then(run_search);

    let response = match result {
        Ok(response) => response,
        Err(error) => SearchResponse {
            success: false,
            error,
            files_searched: 0,
            skipped_paths: 0,
            skipped_examples: Vec::new(),
            timed_out: false,
            long_line_files: 0,
            long_line_examples: Vec::new(),
            blocks: Vec::new(),
        },
    };

    let json = serde_json::to_string(&response).unwrap_or_else(|error| {
        format!(
            r#"{{"success":false,"error":"failed to encode native grep result: {}","filesSearched":0,"blocks":[]}}"#,
            escape_json_fragment(&error.to_string())
        )
    });
    env.new_string(json)
        .map(|value| value.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn read_options(
    env: &mut JNIEnv,
    path: JString,
    patterns: JObjectArray,
    file_pattern: JString,
    case_insensitive: bool,
    context_lines: jint,
    max_results: jint,
) -> Result<SearchOptions, String> {
    let path: String = env
        .get_string(&path)
        .map_err(|error| format!("failed to read path: {error}"))?
        .into();
    let file_pattern: String = env
        .get_string(&file_pattern)
        .map_err(|error| format!("failed to read file pattern: {error}"))?
        .into();
    let pattern_count = env
        .get_array_length(&patterns)
        .map_err(|error| format!("failed to read pattern count: {error}"))?;
    let mut pattern_values = Vec::with_capacity(pattern_count as usize);
    for index in 0..pattern_count {
        let pattern = env
            .get_object_array_element(&patterns, index)
            .map_err(|error| format!("failed to read pattern {index}: {error}"))?;
        let pattern: String = env
            .get_string(&JString::from(pattern))
            .map_err(|error| format!("failed to convert pattern {index}: {error}"))?
            .into();
        if !pattern.trim().is_empty() {
            pattern_values.push(pattern);
        }
    }

    if path.trim().is_empty() {
        return Err("path is required".to_string());
    }
    if pattern_values.is_empty() {
        return Err("pattern is required".to_string());
    }

    Ok(SearchOptions {
        path: PathBuf::from(path),
        patterns: pattern_values,
        file_pattern,
        case_insensitive,
        context_lines: (context_lines.max(0) as usize).min(MAX_CONTEXT_LINES),
        max_results: max_results.max(0) as usize,
    })
}

/// How long one search may run; the call cannot be stopped from outside once it started.
const SEARCH_TIME_LIMIT: Duration = Duration::from_secs(25);
const MAX_SKIPPED_EXAMPLES: usize = 5;
/// Lines shown around a match, at most.
const MAX_CONTEXT_LINES: usize = 20;
/// Only the start of a very long line is searched and kept; the rest is read past and the
/// file is reported as searched in part.
const MAX_LINE_BYTES: usize = 4 << 20;
const MAX_CONTEXT_CHARS: usize = 4000;
/// How many short lines go by between two looks at the clock.
const LINES_PER_CLOCK_CHECK: usize = 256;

/// What searching one file came to.
enum FileOutcome {
    Binary,
    NoMatch,
    Match(SearchBlock),
    /// Time ran out inside the file; whatever matched before that is kept.
    OutOfTime(Option<SearchBlock>),
}

/// One file's outcome, and whether a line in it was too long to search whole.
struct FileSearch {
    outcome: FileOutcome,
    long_line: bool,
}

fn run_search(options: SearchOptions) -> Result<SearchResponse, String> {
    let matchers = build_matchers(&options)?;
    let include_globs = build_include_globs(&options.file_pattern)?;
    let exclude_globs = build_exclude_globs()?;
    let deadline = Instant::now() + SEARCH_TIME_LIMIT;
    let mut files_searched = 0usize;
    let mut skipped_paths = 0usize;
    let mut skipped_examples = Vec::new();
    let mut timed_out = false;
    let mut long_line_files = 0usize;
    let mut long_line_examples = Vec::new();
    let mut blocks = Vec::new();

    if options.max_results == 0 {
        return Ok(SearchResponse {
            success: true,
            error: String::new(),
            files_searched,
            skipped_paths,
            skipped_examples,
            timed_out,
            long_line_files,
            long_line_examples,
            blocks,
        });
    }

    // The path itself must be there and readable; anything unreadable below it is passed over,
    // as ripgrep does, instead of failing the whole search.
    let root = std::fs::metadata(&options.path)
        .map_err(|error| format!("cannot read {}: {error}", options.path.display()))?;
    if root.is_dir() {
        std::fs::read_dir(&options.path)
            .map_err(|error| format!("cannot read folder {}: {error}", options.path.display()))?;
    }
    let single_file = root.is_file();

    let mut walker = WalkBuilder::new(&options.path);
    walker.hidden(false);
    walker.git_ignore(true);
    walker.git_global(true);
    walker.git_exclude(true);
    walker.parents(true);

    let mut skip = |path: Option<&Path>, reason: String| {
        skipped_paths += 1;
        if skipped_examples.len() < MAX_SKIPPED_EXAMPLES {
            // The path stays whole so it can be searched again as it is; only the reason is cut.
            let reason = clip_text(&reason, 160);
            skipped_examples.push(match path {
                Some(path) => format!("{} ({reason})", path.display()),
                None => reason,
            });
        }
    };

    for entry in walker.build() {
        if Instant::now() >= deadline {
            timed_out = true;
            break;
        }
        let entry = match entry {
            Ok(entry) => entry,
            Err(error) => {
                // The path asked for itself failing is an error, not a part passed over.
                if single_file || error.depth() == Some(0) {
                    return Err(error.to_string());
                }
                // Errors without a depth come from reading .gitignore-style rules above the
                // folder; the walk still goes on through everything, so nothing is passed over.
                if error.depth().is_none() {
                    continue;
                }
                let reason = error
                    .io_error()
                    .map(|io| io.to_string())
                    .unwrap_or_else(|| error.to_string());
                skip(error_path(&error), reason);
                continue;
            }
        };
        let file_type = entry.file_type();
        if !file_type.map(|value| value.is_file()).unwrap_or(false) {
            continue;
        }

        let path = entry.path();
        if !path_matches(path, &options.path, include_globs.as_ref(), &exclude_globs) {
            continue;
        }

        let searched = match search_file(path, &matchers, options.context_lines, deadline) {
            Ok(searched) => searched,
            Err(error) => {
                if single_file {
                    return Err(format!("cannot read {}: {error}", path.display()));
                }
                skip(Some(path), error.to_string());
                continue;
            }
        };
        if searched.long_line {
            long_line_files += 1;
            if long_line_examples.len() < MAX_SKIPPED_EXAMPLES {
                long_line_examples.push(path.display().to_string());
            }
        }
        match searched.outcome {
            FileOutcome::Binary => {}
            FileOutcome::NoMatch => files_searched += 1,
            FileOutcome::Match(block) => {
                files_searched += 1;
                blocks.push(block);
                if blocks.len() >= options.max_results {
                    break;
                }
            }
            FileOutcome::OutOfTime(block) => {
                // Searched in part; `timed_out` says so.
                files_searched += 1;
                if let Some(block) = block {
                    blocks.push(block);
                }
                timed_out = true;
                break;
            }
        }
    }

    Ok(SearchResponse {
        success: true,
        error: String::new(),
        files_searched,
        skipped_paths,
        skipped_examples,
        timed_out,
        long_line_files,
        long_line_examples,
        blocks,
    })
}

/// The path an error from the folder walk is about, when it names one.
fn error_path(error: &ignore::Error) -> Option<&Path> {
    match error {
        ignore::Error::WithPath { path, .. } => Some(path.as_path()),
        ignore::Error::WithDepth { err, .. } | ignore::Error::WithLineNumber { err, .. } => {
            error_path(err)
        }
        _ => None,
    }
}

fn build_matchers(options: &SearchOptions) -> Result<Vec<RegexMatcher>, String> {
    options
        .patterns
        .iter()
        .map(|pattern| {
            let mut builder = RegexMatcherBuilder::new();
            builder.case_insensitive(options.case_insensitive);
            builder
                .build(pattern)
                .map_err(|error| format!("invalid regex `{pattern}`: {error}"))
        })
        .collect()
}

fn build_include_globs(file_pattern: &str) -> Result<Option<GlobSet>, String> {
    let pattern = file_pattern.trim();
    if pattern.is_empty() || pattern == "*" {
        return Ok(None);
    }

    let mut builder = GlobSetBuilder::new();
    builder.add(Glob::new(pattern).map_err(|error| error.to_string())?);
    if !pattern.contains('/') && !pattern.contains('\\') {
        builder.add(Glob::new(&format!("**/{pattern}")).map_err(|error| error.to_string())?);
    }
    builder.build().map(Some).map_err(|error| error.to_string())
}

fn build_exclude_globs() -> Result<GlobSet, String> {
    let mut builder = GlobSetBuilder::new();
    for pattern in [
        ".backup/**",
        "**/.backup/**",
        ".operit/**",
        "**/.operit/**",
        "backup/**",
        "**/backup/**",
    ] {
        builder.add(Glob::new(pattern).map_err(|error| error.to_string())?);
    }
    builder.build().map_err(|error| error.to_string())
}

fn path_matches(
    path: &Path,
    root: &Path,
    include_globs: Option<&GlobSet>,
    exclude_globs: &GlobSet,
) -> bool {
    let relative = path.strip_prefix(root).unwrap_or(path);
    if exclude_globs.is_match(relative) || exclude_globs.is_match(path) {
        return false;
    }
    match include_globs {
        Some(globs) => globs.is_match(relative) || globs.is_match(path),
        None => true,
    }
}

/// Searches one file line by line, without keeping the file in memory. A file whose first 8 KB
/// hold a zero byte is binary and left alone. A file that cannot be opened or read is an error,
/// so the caller can tell it from a binary one.
fn search_file(
    path: &Path,
    matchers: &[RegexMatcher],
    context_lines: usize,
    deadline: Instant,
) -> io::Result<FileSearch> {
    let file = File::open(path)?;
    let mut reader = BufReader::with_capacity(8192, file);
    if reader.fill_buf()?.contains(&0) {
        return Ok(FileSearch {
            outcome: FileOutcome::Binary,
            long_line: false,
        });
    }

    let mut block = BlockBuilder::new(context_lines);
    let mut line = Vec::new();
    let mut line_number = 0usize;
    let mut long_line = false;
    loop {
        let check_clock = line_number % LINES_PER_CLOCK_CHECK == 0;
        let cut = match read_line_bounded(&mut reader, &mut line, deadline, check_clock)? {
            LineRead::End => break,
            LineRead::OutOfTime => {
                return Ok(FileSearch {
                    outcome: FileOutcome::OutOfTime(block.finish(path)),
                    long_line,
                })
            }
            LineRead::Line { cut } => cut,
        };
        line_number += 1;
        long_line |= cut;
        if cut {
            drop_partial_char(&mut line);
        }
        let text = String::from_utf8_lossy(&line);
        // A cut line has no real end here, so its end is left as it is and a match has to end
        // before the cut: `$` or `\b` must not take the cut for the end of the line.
        let text = if cut { &*text } else { text.trim_end_matches('\r') };
        let bytes = text.as_bytes();
        let is_match = matchers.iter().any(|matcher| {
            if cut {
                matches_before_end(matcher, bytes)
            } else {
                matcher.is_match(bytes).unwrap_or(false)
            }
        });
        block.add_line(line_number, text, is_match);
    }

    Ok(FileSearch {
        outcome: match block.finish(path) {
            Some(found) => FileOutcome::Match(found),
            None => FileOutcome::NoMatch,
        },
        long_line,
    })
}

/// Whether the text holds a match that ends before its last byte.
fn matches_before_end(matcher: &RegexMatcher, text: &[u8]) -> bool {
    let mut found = false;
    let _ = matcher.find_iter(text, |found_match| {
        found = found_match.end() < text.len();
        !found
    });
    found
}

/// Drops a UTF-8 character the cut went through, so its first bytes do not turn into a
/// stand-in character that looks like a word boundary.
fn drop_partial_char(bytes: &mut Vec<u8>) {
    let len = bytes.len();
    for back in 1..=min(4, len) {
        let byte = bytes[len - back];
        if byte & 0b1100_0000 == 0b1000_0000 {
            continue; // a continuation byte; the character starts further back
        }
        let needed = match byte {
            0xC0..=0xDF => 2,
            0xE0..=0xEF => 3,
            0xF0..=0xF7 => 4,
            _ => 1,
        };
        if needed > back {
            bytes.truncate(len - back);
        }
        return;
    }
}

enum LineRead {
    /// A line; `cut` when it was longer than `MAX_LINE_BYTES` and only its start was kept.
    Line { cut: bool },
    End,
    OutOfTime,
}

/// Reads one line into `line` (without the newline), keeping at most `MAX_LINE_BYTES` of it and
/// reading past the rest. The clock is looked at before every further chunk of a long line.
fn read_line_bounded(
    reader: &mut BufReader<File>,
    line: &mut Vec<u8>,
    deadline: Instant,
    check_clock: bool,
) -> io::Result<LineRead> {
    line.clear();
    let mut read_any = false;
    let mut first_chunk = true;
    let mut cut = false;
    loop {
        if (check_clock || !first_chunk) && Instant::now() >= deadline {
            return Ok(LineRead::OutOfTime);
        }
        first_chunk = false;
        let chunk = reader.fill_buf()?;
        if chunk.is_empty() {
            return Ok(if read_any { LineRead::Line { cut } } else { LineRead::End });
        }
        read_any = true;
        let (taken, consumed, done) = match chunk.iter().position(|&byte| byte == b'\n') {
            Some(end) => (end, end + 1, true),
            None => (chunk.len(), chunk.len(), false),
        };
        let room = MAX_LINE_BYTES.saturating_sub(line.len());
        cut |= taken > room;
        line.extend_from_slice(&chunk[..min(taken, room)]);
        reader.consume(consumed);
        if done {
            return Ok(LineRead::Line { cut });
        }
    }
}

/// Builds the result for one file as lines go by: the matches and a few lines around them,
/// the same lines a full read would show, cut off once there is enough to show.
struct BlockBuilder {
    context_lines: usize,
    before: VecDeque<String>,
    after_left: usize,
    context: Vec<String>,
    context_chars: usize,
    match_count: usize,
    first_match_line: usize,
    first_match_text: String,
    digest: Vec<String>,
}

impl BlockBuilder {
    fn new(context_lines: usize) -> Self {
        Self {
            context_lines,
            before: VecDeque::new(),
            after_left: 0,
            context: Vec::new(),
            context_chars: 0,
            match_count: 0,
            first_match_line: 0,
            first_match_text: String::new(),
            digest: Vec::new(),
        }
    }

    fn add_line(&mut self, line_number: usize, text: &str, is_match: bool) {
        if is_match {
            self.match_count += 1;
            if self.match_count == 1 {
                self.first_match_line = line_number;
                self.first_match_text = clip_text(text, 300);
            }
            if self.digest.len() < 5 {
                self.digest.push(clip_text(text, 80));
            }
            while let Some(earlier) = self.before.pop_front() {
                self.show(earlier);
            }
            self.show(clip_text(text, 400));
            self.after_left = self.context_lines;
        } else if self.after_left > 0 {
            self.after_left -= 1;
            self.show(clip_text(text, 400));
        } else if self.context_lines > 0 && self.context_chars < MAX_CONTEXT_CHARS {
            if self.before.len() == self.context_lines {
                self.before.pop_front();
            }
            self.before
                .push_back(clip_text(text, 400));
        }
    }

    fn show(&mut self, line: String) {
        if self.context_chars >= MAX_CONTEXT_CHARS {
            return;
        }
        self.context_chars += line.chars().count() + 1;
        self.context.push(line);
    }

    fn finish(self, path: &Path) -> Option<SearchBlock> {
        if self.match_count == 0 {
            return None;
        }
        let line_content = if self.match_count == 1 {
            self.first_match_text
        } else {
            let digest = self.digest.join(" | ");
            format!("{} matches: {}...", self.match_count, clip_text(&digest, 200))
        };
        Some(SearchBlock {
            file_path: path.to_string_lossy().to_string(),
            first_match_line: self.first_match_line,
            line_content,
            match_context: clip_text(&self.context.join("\n"), MAX_CONTEXT_CHARS),
            match_count: self.match_count,
        })
    }
}

/// Cuts text to at most `max_chars` characters, the closing "..." included.
fn clip_text(text: &str, max_chars: usize) -> String {
    if text.chars().count() <= max_chars {
        return text.to_string();
    }
    let mut clipped = text
        .chars()
        .take(max_chars.saturating_sub(3))
        .collect::<String>();
    clipped.push_str("...");
    clipped
}
fn escape_json_fragment(text: &str) -> String {
    text.replace('\\', "\\\\").replace('"', "\\\"")
}
