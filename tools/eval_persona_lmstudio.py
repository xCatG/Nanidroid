#!/usr/bin/env python3
"""Evaluate ghost persona extraction and dialogue generation against a local LM Studio server.

Note: This is a standalone Python 3 stdlib port of `GhostPersonaExtractor` / `GhostPersonaProfile`
for offline host evaluation without a JVM/Android build. Keep parser rules in sync with the Kotlin
implementation under `app/src/main/kotlin/com/cattailsw/nanidroid/ai/`.
"""

from __future__ import annotations

import argparse
import base64
import codecs
import html
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Set, Tuple

DICTIONARY_BYTE_LIMIT = 2 * 1024 * 1024
MAX_PALETTE_SURFACES = 8
MAX_SNIPPET_CHARS = 30
ALLOWED_DICT_EXTENSIONS = {".dic", ".txt", ".kis", ".aya", ".sat"}
SURFACE_ALIAS_FILENAMES = {"surfaces.txt", "surfaces2.txt", "alias.txt"}
SKIPPED_FILENAMES = {
    "descript.txt",
    "install.txt",
    "alias.txt",
    "surfaces.txt",
    "developer_options.txt",
    "satori_conf.txt",
    "yaya.txt",
    "aya.txt",
}
SKIPPED_PREFIXES = ("readme", "updates", "thumbnail", "savedata")
SKIPPED_SUBDIRS = {"profile", "var", "savedata"}
BUILTIN_NON_DIALOGUE_KEYS = {"homeurl", "OnGhostChanging", "OnGhostChanged", "OnInstallFailure"}
SURFACE_PATTERN = re.compile(r"^surface0*([0-9]+)\.png$", re.IGNORECASE)
SAKURA_DIGIT_SURFACE = re.compile(r"\\s[0-9]")
SAKURA_MARKERS = ("\\0", "\\1", "\\h", "\\u", "\\s[", "\\e")
SATORI_HEADER_LINE = re.compile(r"^\s*[＊*]", re.MULTILINE)
SATORI_SPEAKER_PREFIX = re.compile(r"^([01]?)：(.*)$")
KAWARI_ENTRY = re.compile(r"^\s*(?:[A-Za-z0-9_.]+\s*)?[:=]\s*(.+)$")
MACRO_PATTERN = re.compile(r"%[A-Za-z0-9_]+(?:\$[A-Za-z])?")
UNRESOLVED_EXPANSION = re.compile(r"(\$\{|\$\(|%\()")
SATORI_UNRESOLVED_EXPANSION = re.compile(r"（[^）]{1,30}）")
WHITESPACE_PATTERN = re.compile(r"\s+")
HAS_WORD_CHAR = re.compile(r"[\w]", re.UNICODE)
ESCAPED_CHARS = {"\\", "%", "[", "]", ","}


def sanitize_inline(value: str) -> str:
    cleaned = re.sub(r"[\r\n]+", " ", value).replace("##", "")
    return WHITESPACE_PATTERN.sub(" ", cleaned).strip()


def truncate_snippet(text: str) -> str:
    cleaned = WHITESPACE_PATTERN.sub(" ", text).strip()
    if len(cleaned) <= MAX_SNIPPET_CHARS:
        return cleaned
    return cleaned[: MAX_SNIPPET_CHARS - 3].rstrip() + "..."


def format_surface_ranges(surfaces: Set[int]) -> str:
    ordered = sorted(surfaces)
    if not ordered:
        return ""
    ranges: List[str] = []
    start = ordered[0]
    prev = ordered[0]
    for cur in ordered[1:]:
        if cur == prev + 1:
            prev = cur
        else:
            ranges.append(f"{start}" if start == prev else f"{start}-{prev}")
            start = cur
            prev = cur
    ranges.append(f"{start}" if start == prev else f"{start}-{prev}")
    return ", ".join(ranges)


@dataclass(frozen=True)
class DialogueBeat:
    speaker: str
    text: str
    surface: Optional[int] = None


@dataclass(frozen=True)
class DialogueSample:
    beats: List[DialogueBeat]


@dataclass(frozen=True)
class SurfaceHint:
    id: int
    label: Optional[str] = None
    sample_text: Optional[str] = None
    count: int = 0


@dataclass(frozen=True)
class GhostPersonaProfile:
    ghost_name: str
    sakura_name: str
    kero_name: str
    craftman: Optional[str]
    available_surfaces: Set[int]
    samples: List[DialogueSample]
    has_kero: bool = True
    sakura_surfaces: List[SurfaceHint] = field(default_factory=list)
    kero_surfaces: List[SurfaceHint] = field(default_factory=list)

    def allowed_surfaces(self, speaker: str) -> Set[int]:
        sp = speaker.strip().lower()
        if sp == "sakura":
            if not self.available_surfaces:
                return set()
            allowed = {h.id for h in self.sakura_surfaces}
            if 0 in self.available_surfaces:
                allowed.add(0)
            return allowed
        if sp == "kero":
            if not self.has_kero or not self.available_surfaces:
                return set()
            allowed = {h.id for h in self.kero_surfaces}
            if 10 in self.available_surfaces:
                allowed.add(10)
            return allowed
        return set()

    def default_surface(self, speaker: str) -> Optional[int]:
        sp = speaker.strip().lower()
        if sp == "sakura":
            if not self.available_surfaces:
                return None
            if 0 in self.available_surfaces:
                return 0
            return self.sakura_surfaces[0].id if self.sakura_surfaces else None
        if sp == "kero":
            if not self.has_kero or not self.available_surfaces:
                return None
            if 10 in self.available_surfaces:
                return 10
            return self.kero_surfaces[0].id if self.kero_surfaces else None
        return None

    def _format_surface_palette(self, hints: List[SurfaceHint]) -> str:
        parts: List[str] = []
        for hint in hints:
            desc = (
                sanitize_inline(hint.label)
                if hint.label and sanitize_inline(hint.label)
                else (
                    sanitize_inline(hint.sample_text)
                    if hint.sample_text and sanitize_inline(hint.sample_text)
                    else ""
                )
            )
            if desc:
                safe_desc = desc.replace('"', "'")
                parts.append(f'{hint.id} ("{safe_desc}")')
            else:
                parts.append(f"{hint.id}")
        return ", ".join(parts)

    def to_prompt_prefix(self, max_samples: int = 8, max_chars: int = 1800) -> str:
        if max_chars <= 0:
            return ""

        safe_ghost = sanitize_inline(self.ghost_name)
        safe_sakura = sanitize_inline(self.sakura_name)
        safe_kero = sanitize_inline(self.kero_name)
        safe_craftman = sanitize_inline(self.craftman) if self.craftman else ""

        core_lines = [
            "## Character Profile",
            f"- Ghost: {safe_ghost}",
            f'- Sakura (speaker "sakura"): {safe_sakura}',
        ]
        if self.has_kero:
            core_lines.append(f'- Kero (speaker "kero"): {safe_kero}')
        author_line = f"- Author: {safe_craftman}" if safe_craftman else None
        sakura_palette_line = (
            f"- Sakura expressions: {self._format_surface_palette(self.sakura_surfaces)}"
            if self.sakura_surfaces
            else None
        )
        kero_palette_line = (
            f"- Kero expressions: {self._format_surface_palette(self.kero_surfaces)}"
            if self.has_kero and self.kero_surfaces
            else None
        )
        surfaces_line = (
            f"- Available surfaces: {format_surface_ranges(self.available_surfaces)}"
            if self.available_surfaces
            else None
        )

        rule_lines = ["## Rules"]
        if self.has_kero:
            rule_lines.append(f"- Stay in character as {safe_sakura} (sakura) and {safe_kero} (kero).")
            rule_lines.append('- Use only speakers "sakura" or "kero" with short, natural dialogue beats.')
        else:
            rule_lines.append(f"- Stay in character as {safe_sakura} (sakura).")
            rule_lines.append(
                '- Use ONLY speaker "sakura" (solo ghost; never invent "kero" lines) with short, natural dialogue beats.'
            )
        if self.available_surfaces:
            rule_lines.append(
                "- Only reference available surface IDs; avoid inventing missing surfaces."
            )
        rule_lines.append("- Avoid repeating recent lines or generic assistant phrasing.")

        has_palettes = bool(sakura_palette_line or kero_palette_line)
        variants = [
            core_lines
            + [
                ln
                for ln in (author_line, sakura_palette_line, kero_palette_line, surfaces_line)
                if ln
            ],
        ]
        if has_palettes and surfaces_line:
            variants.append(core_lines + [ln for ln in (author_line, surfaces_line) if ln])
        if has_palettes:
            variants.append(
                core_lines
                + [ln for ln in (author_line, sakura_palette_line, kero_palette_line) if ln]
            )
            variants.append(core_lines + [ln for ln in (author_line,) if ln])
        elif surfaces_line:
            variants.append(core_lines + [ln for ln in (author_line,) if ln])
        variants.append(core_lines)

        chosen_profile = "\n".join(core_lines)
        chosen_rules = ""
        for variant in variants:
            p_text = "\n".join(variant)
            r_text = "\n".join(rule_lines)
            if len(p_text) + 2 + len(r_text) <= max_chars:
                chosen_profile = p_text
                chosen_rules = r_text
                break

        if not chosen_rules:
            for keep in range(len(rule_lines), 1, -1):
                r_text = "\n".join(rule_lines[:keep])
                if len(chosen_profile) + 2 + len(r_text) <= max_chars:
                    chosen_rules = r_text
                    break

        if not chosen_rules:
            return chosen_profile[:max_chars].rstrip()

        selected = self.samples[:max_samples] if max_samples > 0 else []
        if not selected:
            return f"{chosen_profile}\n\n{chosen_rules}"

        examples_header = "## Speech Examples"
        base_len = len(chosen_profile) + 2 + len(examples_header) + 2 + len(chosen_rules)
        if base_len >= max_chars:
            return f"{chosen_profile}\n\n{chosen_rules}"

        remaining = max_chars - base_len
        example_blocks: List[str] = []
        for sample in selected:
            idx = len(example_blocks) + 1
            lines = []
            for b_idx, beat in enumerate(sample.beats):
                if b_idx == 0:
                    lines.append(f"{idx}. {beat.speaker}: {beat.text}")
                else:
                    lines.append(f"   {beat.speaker}: {beat.text}")
            block = "\n".join(lines)
            needed = 1 + len(block)
            if needed <= remaining:
                example_blocks.append(block)
                remaining -= needed

        if example_blocks:
            examples_section = "\n".join([examples_header, *example_blocks])
            return f"{chosen_profile}\n\n{examples_section}\n\n{chosen_rules}"
        return f"{chosen_profile}\n\n{chosen_rules}"


def decode_descriptor(raw: bytes) -> Dict[str, str]:
    has_bom = raw.startswith(codecs.BOM_UTF8)
    data = raw[3:] if has_bom else raw
    declared = None
    first_line = data.split(b"\n", 1)[0].decode("latin-1", errors="ignore").strip("\r")
    if first_line.lower().startswith("charset,"):
        declared = first_line.split(",", 1)[1].strip()
    encoding = declared or ("utf-8" if has_bom else "cp932")
    try:
        text = data.decode(encoding, errors="replace")
    except LookupError:
        text = data.decode("cp932", errors="replace")

    fields: Dict[str, str] = {}
    for line in text.splitlines():
        if not line or line.startswith(";") or line.startswith("//"):
            continue
        if "," in line:
            k, v = line.split(",", 1)
            if k:
                fields[k] = v
    return fields


def decode_dictionary_bytes(raw: bytes) -> str:
    if raw.startswith(codecs.BOM_UTF8):
        return raw[3:].decode("utf-8", errors="replace")
    head = raw[:512].decode("latin-1", errors="ignore")
    for line in head.splitlines()[:5]:
        cleaned = line.strip().lstrip("/#").strip()
        if cleaned.lower().startswith("charset,"):
            enc = cleaned.split(",", 1)[1].strip()
            try:
                return raw.decode(enc, errors="replace")
            except LookupError:
                pass
    try:
        return raw.decode("utf-8", errors="strict")
    except UnicodeDecodeError:
        return raw.decode("cp932", errors="replace")


def parse_surface_aliases(surface_files: Sequence[bytes]) -> Tuple[Dict[int, str], Dict[int, str]]:
    sakura_aliases: Dict[int, str] = {}
    kero_aliases: Dict[int, str] = {}

    for raw_bytes in surface_files:
        content = decode_dictionary_bytes(raw_bytes)
        current_target: Optional[Dict[int, str]] = None
        pending_target: Optional[Dict[int, str]] = None
        brace_depth = 0

        for raw_line in content.splitlines():
            no_comment = raw_line.split("//", 1)[0].strip()
            if not no_comment:
                continue

            if brace_depth == 0:
                lower = no_comment.lower()
                matched_target: Optional[Dict[int, str]] = None
                if lower.startswith("sakura.surface.alias"):
                    matched_target = sakura_aliases
                elif lower.startswith("kero.surface.alias"):
                    matched_target = kero_aliases

                if matched_target is not None:
                    if "{" in no_comment:
                        current_target = matched_target
                        brace_depth = no_comment.count("{") - no_comment.count("}")
                        if brace_depth <= 0:
                            current_target = None
                            brace_depth = 0
                    else:
                        pending_target = matched_target
                    continue

                if pending_target is not None and no_comment.startswith("{"):
                    current_target = pending_target
                    pending_target = None
                    brace_depth = no_comment.count("{") - no_comment.count("}")
                    if brace_depth <= 0:
                        current_target = None
                        brace_depth = 0
                    continue

                pending_target = None
                continue

            brace_depth += no_comment.count("{") - no_comment.count("}")
            if brace_depth <= 0:
                current_target = None
                brace_depth = 0
                continue

            if current_target is None or "," not in no_comment:
                continue
            lhs, rhs = (part.strip() for part in no_comment.split(",", 1))
            if not lhs or not rhs:
                continue

            rhs_inner = rhs.lstrip("[").rstrip("]")
            rhs_parts = [p.strip() for p in rhs_inner.split(",") if p.strip()]
            rhs_ids: List[int] = []
            for p in rhs_parts:
                try:
                    rhs_ids.append(int(p))
                except ValueError:
                    pass

            if rhs_ids:
                if not lhs.isdigit():
                    label = lhs[:MAX_SNIPPET_CHARS]
                    for sid in rhs_ids:
                        current_target.setdefault(sid, label)
            else:
                try:
                    lhs_id = int(lhs)
                except ValueError:
                    lhs_id = None
                rhs_label = rhs_inner.strip()
                if lhs_id is not None and rhs_label and not rhs_label.isdigit():
                    current_target.setdefault(lhs_id, rhs_label[:MAX_SNIPPET_CHARS])

    return sakura_aliases, kero_aliases


def contains_sakura_marker(text: str) -> bool:
    return any(m in text for m in SAKURA_MARKERS) or bool(SAKURA_DIGIT_SURFACE.search(text))


def extract_satori_scripts(content: str) -> List[str]:
    scripts: List[str] = []
    in_block = False
    current_speaker = 0
    buf: List[str] = []

    def flush() -> None:
        nonlocal current_speaker
        built = "".join(buf).strip()
        if built and (contains_sakura_marker(built) or "：" in built):
            scripts.append(built)
        buf.clear()
        current_speaker = 0

    def append_line_body(text: str) -> None:
        nonlocal current_speaker
        idx = 0
        length = len(text)
        while idx < length:
            ch = text[idx]
            if ch == "\\" and idx + 1 < length:
                tag = text[idx + 1]
                if tag in ESCAPED_CHARS:
                    buf.append(ch + tag)
                    idx += 2
                    continue
                if tag in ("0", "h"):
                    current_speaker = 0
                elif tag in ("1", "u"):
                    current_speaker = 1
                buf.append(ch + tag)
                idx += 2
                continue
            if ch == "（" and _parse_satori_surface_at(text, idx) is not None:
                close_idx = text.find("）", idx + 1)
                buf.append(text[idx : close_idx + 1])
                idx = close_idx + 1
                continue
            if ch == "：":
                current_speaker = 1 - current_speaker
                buf.append("\\0" if current_speaker == 0 else "\\1")
                idx += 1
                continue
            buf.append(ch)
            idx += 1
        buf.append(" ")

    for raw_line in content.splitlines():
        trimmed = raw_line.strip()
        if trimmed.startswith(("＃", "#", "//")):
            continue
        if trimmed.startswith("＊") or (trimmed.startswith("*") and not trimmed.startswith("*/")):
            flush()
            in_block = True
            continue
        if trimmed.startswith("＠"):
            flush()
            in_block = False
            continue
        if not in_block:
            continue
        if not trimmed:
            if buf:
                flush()
            continue
        if trimmed.startswith(("＄", "＞", "＿")):
            continue
        m = SATORI_SPEAKER_PREFIX.match(trimmed)
        if m:
            explicit, body = m.group(1), m.group(2).strip()
            if explicit == "0":
                next_speaker = 0
            elif explicit == "1":
                next_speaker = 1
            else:
                next_speaker = 0 if not buf else 1 - current_speaker
            current_speaker = next_speaker
            if body:
                buf.append("\\0" if next_speaker == 0 else "\\1")
                append_line_body(body)
        else:
            if not buf and not contains_sakura_marker(trimmed):
                buf.append("\\0")
            append_line_body(trimmed)
    flush()
    return scripts


def extract_yaya_scripts(content: str) -> List[str]:
    scripts: List[str] = []
    pending_group: List[str] = []
    brace_depth = 0
    i = 0
    n = len(content)

    def flush_group() -> None:
        if pending_group:
            joined = "".join(pending_group)
            pending_group.clear()
            if joined and contains_sakura_marker(joined):
                scripts.append(joined)

    while i < n:
        c = content[i]
        if c == "/" and i + 1 < n:
            if content[i + 1] == "/":
                i += 2
                while i < n and content[i] != "\n":
                    i += 1
                continue
            if content[i + 1] == "*":
                i += 2
                while i + 1 < n and not (content[i] == "*" and content[i + 1] == "/"):
                    i += 1
                i += 2
                continue
        if c == "{":
            flush_group()
            brace_depth += 1
            i += 1
            continue
        if c == "}":
            flush_group()
            if brace_depth > 0:
                brace_depth -= 1
            i += 1
            continue
        if c == '"' or (c == "'" and (i == 0 or not content[i - 1].isalnum())):
            quote = c
            i += 1
            lit: List[str] = []
            closed = False
            while i < n:
                ch = content[i]
                if ch == quote:
                    closed = True
                    i += 1
                    break
                if ch == "\\" and i + 1 < n and content[i + 1] == quote:
                    lit.append(quote)
                    i += 2
                    continue
                if ch in ("\n", "\r"):
                    break
                lit.append(ch)
                i += 1
            candidate = "".join(lit)
            if closed and candidate:
                if brace_depth > 0:
                    pending_group.append(candidate)
                elif contains_sakura_marker(candidate):
                    scripts.append(candidate)
            else:
                flush_group()
            continue
        if not c.isspace():
            flush_group()
        i += 1
    flush_group()
    return scripts


def extract_candidate_scripts(filename: str, content: str) -> List[str]:
    return extract_candidate_scripts_with_kind(filename, content)[0]


def extract_candidate_scripts_with_kind(filename: str, content: str) -> Tuple[List[str], bool]:
    ext = Path(filename).suffix.lower().lstrip(".")
    if ext == "sat" or SATORI_HEADER_LINE.search(content):
        return extract_satori_scripts(content), True

    results: List[str] = []
    if ext == "txt":
        for line in content.lstrip("\ufeff").splitlines():
            if not line or line.startswith(";"):
                continue
            if "," in line:
                key, val = line.split(",", 1)
                if key not in BUILTIN_NON_DIALOGUE_KEYS and contains_sakura_marker(val):
                    results.append(val)
    if ext in ("dic", "aya") or "{" in content:
        results.extend(extract_yaya_scripts(content))
    if ext == "kis" or ":" in content or "=" in content:
        for line in content.splitlines():
            trimmed = line.strip()
            if not trimmed or trimmed.startswith(("#", "//")):
                continue
            m = KAWARI_ENTRY.match(trimmed)
            if m and contains_sakura_marker(m.group(1)):
                results.append(m.group(1).strip())
    return results, False


def _skip_balanced(script: str, start: int, open_ch: str, close_ch: str) -> int:
    depth = 1
    i = start
    while i < len(script) and depth > 0:
        if script[i] == open_ch:
            depth += 1
        elif script[i] == close_ch:
            depth -= 1
        i += 1
    return i


def _skip_bracket(script: str, start: int) -> int:
    if start >= len(script) or script[start] != "[":
        return start
    i = start + 1
    while i < len(script) and script[i] != "]":
        if script[i] == "\\" and i + 1 < len(script) and script[i + 1] in ESCAPED_CHARS:
            i += 2
        else:
            i += 1
    return i + 1 if i < len(script) else len(script)


def _read_int_tag_argument(script: str, start: int) -> Tuple[Optional[int], int]:
    if start >= len(script):
        return None, start
    if script[start] == "[":
        end = _skip_bracket(script, start)
        raw = script[start + 1 : end - 1] if end > start + 1 and script[end - 1] == "]" else script[start + 1 : end]
        try:
            return int(raw.strip()), end
        except ValueError:
            return None, end
    if script[start].isdigit():
        return int(script[start]), start + 1
    return None, start


def _parse_satori_surface_at(script: str, start: int) -> Optional[Tuple[int, int]]:
    if start >= len(script) or script[start] != "（":
        return None
    digits: List[str] = []
    j = start + 1
    while j < len(script):
        c = script[j]
        if "0" <= c <= "9":
            digits.append(c)
        elif "０" <= c <= "９":
            digits.append(chr(ord("0") + ord(c) - ord("０")))
        else:
            break
        j += 1
    if not digits or j >= len(script) or script[j] != "）":
        return None
    return int("".join(digits)), j + 1


def parse_sakurascript_to_beats(
    script: str, sakura_name: str = "", kero_name: str = "", is_satori: bool = False
) -> List[DialogueBeat]:
    beats: List[DialogueBeat] = []
    speaker = "sakura"
    sakura_surface: Optional[int] = None
    kero_surface: Optional[int] = None
    beat_surface: Optional[int] = None
    buf: List[str] = []

    def active_surface() -> Optional[int]:
        if speaker == "sakura":
            return sakura_surface
        if speaker == "kero":
            return kero_surface
        return None

    def record_surface(surface_id: int) -> None:
        nonlocal sakura_surface, kero_surface, beat_surface
        if surface_id < 0:
            return
        is_blank = not "".join(buf).strip()
        if speaker == "sakura":
            sakura_surface = surface_id
            if is_blank:
                beat_surface = surface_id
        elif speaker == "kero":
            kero_surface = surface_id
            if is_blank:
                beat_surface = surface_id

    def flush() -> None:
        nonlocal beat_surface
        cleaned = WHITESPACE_PATTERN.sub(" ", "".join(buf)).strip()
        buf.clear()
        if not cleaned or speaker == "other":
            beat_surface = active_surface()
            return
        if beats and beats[-1].speaker == speaker:
            merged = WHITESPACE_PATTERN.sub(" ", f"{beats[-1].text} {cleaned}").strip()
            beats[-1] = DialogueBeat(speaker, merged, beats[-1].surface if beats[-1].surface is not None else beat_surface)
        else:
            beats.append(DialogueBeat(speaker, cleaned, beat_surface))
        beat_surface = active_surface()

    def switch_speaker(next_speaker: str) -> None:
        nonlocal speaker, beat_surface
        if speaker != next_speaker:
            flush()
            speaker = next_speaker
            beat_surface = active_surface()

    i = 0
    n = len(script)
    while i < n:
        ch = script[i]
        if ch == "\\" and i + 1 < n and script[i + 1] in ESCAPED_CHARS:
            buf.append(script[i + 1])
            i += 2
            continue
        if is_satori and ch == "（":
            parsed_satori = _parse_satori_surface_at(script, i)
            if parsed_satori is not None:
                record_surface(parsed_satori[0])
                i = parsed_satori[1]
                continue
        if ch == "$" and i + 1 < n and script[i + 1] in ("{", "("):
            close_ch = "}" if script[i + 1] == "{" else ")"
            i = _skip_balanced(script, i + 2, script[i + 1], close_ch)
            continue
        if ch == "%":
            if i + 1 < n and script[i + 1] in ("(", "["):
                close_ch = ")" if script[i + 1] == "(" else "]"
                i = _skip_balanced(script, i + 2, script[i + 1], close_ch)
                continue
            if script.startswith("%selfname2", i):
                i += len("%selfname2")
                if sakura_name:
                    buf.append(sakura_name)
            elif script.startswith("%selfname", i):
                i += len("%selfname")
                if sakura_name:
                    buf.append(sakura_name)
            elif script.startswith("%keroname", i):
                i += len("%keroname")
                if kero_name:
                    buf.append(kero_name)
            else:
                m = MACRO_PATTERN.match(script, i)
                if m:
                    i = m.end()
                else:
                    buf.append("%")
                    i += 1
            continue
        if ch != "\\":
            buf.append(ch)
            i += 1
            continue

        i += 1
        if i >= n:
            break
        tag = script[i]
        i += 1
        if tag in ("0", "h"):
            switch_speaker("sakura")
        elif tag in ("1", "u"):
            switch_speaker("kero")
        elif tag == "p":
            p_id, i = _read_int_tag_argument(script, i)
            if p_id == 0:
                switch_speaker("sakura")
            elif p_id == 1:
                switch_speaker("kero")
            else:
                switch_speaker("other")
        elif tag == "n":
            i = _skip_bracket(script, i)
            buf.append(" ")
        elif tag == "_":
            if i < n:
                sub = script[i]
                i += 1
                if sub == "n":
                    buf.append(" ")
                elif sub in ("q", "s", "V"):
                    pass
                else:
                    i = _skip_bracket(script, i)
        elif tag == "s":
            surface_id, i = _read_int_tag_argument(script, i)
            if surface_id is not None:
                record_surface(surface_id)
        elif tag in ("i", "w", "b"):
            if i < n and script[i] == "[":
                i = _skip_bracket(script, i)
            elif i < n and script[i].isdigit():
                i += 1
        elif tag in ("q", "!"):
            i = _skip_bracket(script, i)
        elif tag in ("c", "e", "-", "4", "5", "6", "v"):
            pass
        else:
            i = _skip_bracket(script, i)

    flush()
    return beats


def is_dictionary_candidate(filename: str) -> bool:
    lower = filename.lower()
    if lower in SKIPPED_FILENAMES or lower.startswith(SKIPPED_PREFIXES) or lower.endswith(("_savedata.txt", "_savedata.sat")):
        return False
    return Path(lower).suffix in ALLOWED_DICT_EXTENSIONS


def _pick_spread(items: List[DialogueSample], count: int) -> List[DialogueSample]:
    if count <= 0 or not items:
        return []
    if len(items) <= count:
        return items
    if count == 1:
        return [items[0]]
    step = (len(items) - 1) / float(count - 1)
    seen_indices: Set[int] = set()
    picked: List[DialogueSample] = []
    for idx in range(count):
        pos = min(max(int(idx * step), 0), len(items) - 1)
        if pos not in seen_indices:
            seen_indices.add(pos)
            picked.append(items[pos])
    return picked


def select_diverse_samples(samples: List[DialogueSample], max_samples: int) -> List[DialogueSample]:
    if max_samples <= 0 or not samples:
        return []
    if len(samples) <= max_samples:
        return samples

    multi = [s for s in samples if len({b.speaker for b in s.beats}) > 1]
    single = [s for s in samples if len({b.speaker for b in s.beats}) <= 1]
    target_multi = min(len(multi), (max_samples + 1) // 2)
    selected = _pick_spread(multi, target_multi)
    selected.extend(_pick_spread(single, max_samples - len(selected)))

    if len(selected) < max_samples:
        used = {"\n".join(f"{b.speaker}:{b.text}" for b in s.beats) for s in selected}
        for s in samples:
            if len(selected) >= max_samples:
                break
            key = "\n".join(f"{b.speaker}:{b.text}" for b in s.beats)
            if key not in used:
                used.add(key)
                selected.append(s)
    return selected


def _build_surface_palette(
    observed: Dict[int, Tuple[int, Optional[str]]],
    available_surfaces: Set[int],
    aliases: Dict[int, str],
) -> List[SurfaceHint]:
    if not available_surfaces or not observed:
        return []
    filtered = [
        (sid, count, snippet)
        for sid, (count, snippet) in observed.items()
        if sid in available_surfaces
    ]
    filtered.sort(key=lambda item: (-item[1], item[0]))
    return [
        SurfaceHint(
            id=sid,
            label=aliases.get(sid),
            sample_text=snippet,
            count=count,
        )
        for sid, count, snippet in filtered[:MAX_PALETTE_SURFACES]
    ]


def _is_credible_beat(beat: DialogueBeat, is_satori: bool) -> bool:
    return (
        bool(HAS_WORD_CHAR.search(beat.text))
        and not UNRESOLVED_EXPANSION.search(beat.text)
        and (not is_satori or not SATORI_UNRESOLVED_EXPANSION.search(beat.text))
    )


def _resolve_archive_shell_prefix(names: Sequence[str]) -> Optional[str]:
    if any(n.lower().startswith("shell/master/") for n in names):
        return "shell/master/"
    subdirs = []
    for n in names:
        lower = n.lower()
        if lower.startswith("shell/"):
            rest = lower[len("shell/") :]
            slash = rest.find("/")
            if slash > 0:
                subdirs.append(f"shell/{rest[: slash + 1]}")
    return min(subdirs) if subdirs else None


def extract_persona(ghost_path: Path, max_samples: int = 8) -> GhostPersonaProfile:
    descript_fields: Dict[str, str] = {}
    surfaces: Set[int] = set()
    surface_alias_files: List[bytes] = []
    dict_files: List[Tuple[str, bytes]] = []
    fallback_name = ghost_path.stem if ghost_path.is_file() else ghost_path.name

    if ghost_path.is_file():
        with zipfile.ZipFile(ghost_path, "r") as zf:
            names = [n.replace("\\", "/").lstrip("/") for n in zf.namelist() if not n.endswith("/")]
            prefix = ""
            if not any(n.lower() == "ghost/master/descript.txt" for n in names):
                nested = next(
                    (n for n in names if n.lower().endswith("/ghost/master/descript.txt")), None
                )
                if nested:
                    prefix = nested.split("ghost/master/", 1)[0]
            rel_names = [
                n[len(prefix) :] if prefix else n
                for n in names
                if not prefix or n.startswith(prefix)
            ]
            shell_prefix = _resolve_archive_shell_prefix(rel_names)
            for info in sorted(zf.infolist(), key=lambda x: x.filename):
                if info.is_dir():
                    continue
                norm = info.filename.replace("\\", "/").lstrip("/")
                if prefix and not norm.startswith(prefix):
                    continue
                rel = norm[len(prefix) :] if prefix else norm
                lower = rel.lower()
                if lower == "ghost/master/descript.txt":
                    descript_fields = decode_descriptor(zf.read(info))
                elif shell_prefix and lower.startswith(shell_prefix) and "/" not in lower[len(shell_prefix) :]:
                    fname_lower = Path(rel).name.lower()
                    m = SURFACE_PATTERN.match(Path(rel).name)
                    if m:
                        surfaces.add(int(m.group(1)))
                    elif fname_lower in SURFACE_ALIAS_FILENAMES and info.file_size <= DICTIONARY_BYTE_LIMIT:
                        surface_alias_files.append(zf.read(info))
                elif lower.startswith("ghost/master/"):
                    segments = lower[len("ghost/master/") :].split("/")
                    if any(seg in SKIPPED_SUBDIRS for seg in segments[:-1]):
                        continue
                    fname = Path(rel).name
                    if is_dictionary_candidate(fname):
                        if info.file_size > DICTIONARY_BYTE_LIMIT:
                            continue
                        dict_files.append((fname, zf.read(info)))
    elif ghost_path.is_dir():
        descript_file = ghost_path / "ghost" / "master" / "descript.txt"
        if descript_file.is_file():
            descript_fields = decode_descriptor(descript_file.read_bytes())
        shell_dir = ghost_path / "shell" / "master"
        if not shell_dir.is_dir():
            shell_root = ghost_path / "shell"
            if shell_root.is_dir():
                shell_dir = next(
                    (c for c in sorted(shell_root.iterdir(), key=lambda p: p.name.lower()) if c.is_dir()),
                    shell_dir,
                )
        if shell_dir.is_dir():
            for child in sorted(shell_dir.iterdir(), key=lambda p: p.name.lower()):
                if child.is_file():
                    m = SURFACE_PATTERN.match(child.name)
                    if m:
                        surfaces.add(int(m.group(1)))
                    elif child.name.lower() in SURFACE_ALIAS_FILENAMES and child.stat().st_size <= DICTIONARY_BYTE_LIMIT:
                        surface_alias_files.append(child.read_bytes())
        master_dir = ghost_path / "ghost" / "master"
        if master_dir.is_dir():
            for root, dirs, files in os.walk(master_dir):
                dirs[:] = [d for d in dirs if d.lower() not in SKIPPED_SUBDIRS]
                for fname in sorted(files):
                    if is_dictionary_candidate(fname):
                        fpath = Path(root) / fname
                        if fpath.stat().st_size > DICTIONARY_BYTE_LIMIT:
                            continue
                        dict_files.append((fname, fpath.read_bytes()))
    else:
        raise FileNotFoundError(f"Ghost path not found: {ghost_path}")

    ghost_name = descript_fields.get("name", "").strip() or fallback_name
    sakura_name = descript_fields.get("sakura.name", "").strip() or "Sakura"
    kero_name = descript_fields.get("kero.name", "").strip() or "Kero"
    craftman = (
        descript_fields.get("craftmanw", "").strip()
        or descript_fields.get("craftman", "").strip()
        or None
    )

    sakura_aliases, kero_aliases = parse_surface_aliases(surface_alias_files)
    sakura_observed: Dict[int, Tuple[int, Optional[str]]] = {}
    kero_observed: Dict[int, Tuple[int, Optional[str]]] = {}

    seen: Set[str] = set()
    samples: List[DialogueSample] = []
    has_kero = False
    for fname, raw_bytes in dict_files:
        text = decode_dictionary_bytes(raw_bytes)
        scripts, is_satori = extract_candidate_scripts_with_kind(fname, text)
        for script in scripts:
            beats = parse_sakurascript_to_beats(script, sakura_name, kero_name, is_satori=is_satori)
            if not beats:
                continue
            if any(b.speaker == "kero" and _is_credible_beat(b, is_satori) for b in beats):
                has_kero = True
            total_chars = sum(len(b.text) for b in beats)
            if total_chars < 4 or total_chars > 320:
                continue
            if not all(_is_credible_beat(b, is_satori) for b in beats):
                continue
            for beat in beats:
                if beat.surface is not None:
                    target = sakura_observed if beat.speaker == "sakura" else kero_observed
                    prev_count, prev_snippet = target.get(beat.surface, (0, None))
                    target[beat.surface] = (
                        prev_count + 1,
                        prev_snippet if prev_snippet is not None else truncate_snippet(beat.text),
                    )
            key = "\n".join(f"{b.speaker}:{b.text}" for b in beats)
            if key not in seen:
                seen.add(key)
                samples.append(DialogueSample(beats))

    sakura_surfaces = _build_surface_palette(sakura_observed, surfaces, sakura_aliases)
    kero_surfaces = _build_surface_palette(kero_observed, surfaces, kero_aliases) if has_kero else []

    return GhostPersonaProfile(
        ghost_name=ghost_name,
        sakura_name=sakura_name,
        kero_name=kero_name,
        craftman=craftman,
        available_surfaces=surfaces,
        samples=select_diverse_samples(samples, max_samples),
        has_kero=has_kero,
        sakura_surfaces=sakura_surfaces,
        kero_surfaces=kero_surfaces,
    )


DEFAULT_TOPICS: Tuple[str, ...] = (
    "a craving for a snack or warm drink right now",
    "the weather or season outside the window",
    "reminding the user to stretch or take a short break",
    "a small silly disagreement or harmless rumor between the two of them",
    "noticing the time of day and what they feel like doing next",
    "something curious they just noticed on the user's screen or desk",
)

SOLO_DEFAULT_TOPICS: Tuple[str, ...] = (
    "a craving for a snack or warm drink right now",
    "the weather or season outside the window",
    "reminding the user to stretch or take a short break",
    "a small daydream or random thought that just popped up",
    "noticing the time of day and what they feel like doing next",
    "something curious they just noticed on the user's screen or desk",
)


def build_chat_payload(
    profile: GhostPersonaProfile,
    prompt_prefix: str,
    recent_lines: Sequence[str],
    turn_index: int,
    model: str,
    temperature: float,
    no_system: bool = False,
    topic: Optional[str] = None,
) -> dict:
    recent_block = ""
    if recent_lines:
        recent_block = (
            "\n\nRecent lines to avoid repeating:\n"
            + "\n".join(f"- {line}" for line in recent_lines[-6:])
        )
    topic_block = f" Topic seed: {topic}." if topic else ""
    sakura_default = profile.default_surface("sakura")
    sakura_ex = sakura_default if sakura_default is not None else 0
    if profile.has_kero:
        kero_default = profile.default_surface("kero")
        kero_ex = kero_default if kero_default is not None else 10
        user_prompt = (
            f"Generate idle banter turn #{turn_index + 1} between {profile.sakura_name} (sakura) "
            f"and {profile.kero_name} (kero).{topic_block} "
            "Address each other by character names in dialogue (never literally 'sakura' or 'kero'). "
            'Respond ONLY as JSON: {"beats":[{"speaker":"sakura","surface":'
            f'{sakura_ex},"text":"..."}},{{"speaker":"kero","surface":{kero_ex},"text":"..."}}]}}'
            f"{recent_block}"
        )
    else:
        user_prompt = (
            f"Generate solo idle line turn #{turn_index + 1} for {profile.sakura_name} (sakura).{topic_block} "
            "Use ONLY speaker 'sakura' (solo ghost). "
            'Respond ONLY as JSON: {"beats":[{"speaker":"sakura","surface":'
            f'{sakura_ex},"text":"..."}}]}}'
            f"{recent_block}"
        )
    messages = (
        [{"role": "user", "content": f"{prompt_prefix}\n\n{user_prompt}"}]
        if no_system
        else [
            {"role": "system", "content": prompt_prefix},
            {"role": "user", "content": user_prompt},
        ]
    )
    return {
        "model": model,
        "temperature": temperature,
        "max_tokens": 256,
        "stream": False,
        "messages": messages,
    }


def _validate_surface(
    raw_surface: object, speaker: str, profile: Optional[GhostPersonaProfile]
) -> Tuple[Optional[int], bool]:
    if profile is None:
        if isinstance(raw_surface, int) and not isinstance(raw_surface, bool):
            return raw_surface, False
        return None, False

    allowed = profile.allowed_surfaces(speaker)
    default_id = profile.default_surface(speaker)
    if raw_surface is None:
        return default_id, False

    parsed_id: Optional[int] = None
    if isinstance(raw_surface, int) and not isinstance(raw_surface, bool):
        parsed_id = raw_surface
    elif isinstance(raw_surface, str):
        try:
            parsed_id = int(raw_surface.strip())
        except ValueError:
            parsed_id = None

    if parsed_id is None:
        return default_id, True
    if allowed and parsed_id not in allowed:
        return default_id, True
    if not allowed:
        return default_id, True
    return parsed_id, False


def parse_generated_beats(
    content: str, profile: Optional[GhostPersonaProfile] = None
) -> Tuple[List[DialogueBeat], int]:
    text = content.strip()
    if text.startswith("```"):
        lines = [ln for ln in text.splitlines() if not ln.strip().startswith("```")]
        text = "\n".join(lines).strip()
    invalid_surfaces = 0
    try:
        data = json.loads(text)
        raw_beats = data.get("beats", [])
        parsed: List[DialogueBeat] = []
        for item in raw_beats:
            if not isinstance(item, dict):
                continue
            raw_speaker = item.get("speaker")
            raw_text = item.get("text")
            speaker = raw_speaker.strip().lower() if isinstance(raw_speaker, str) else ""
            line = WHITESPACE_PATTERN.sub(" ", raw_text).strip() if isinstance(raw_text, str) else ""
            if profile is not None and not profile.has_kero and speaker == "kero":
                continue
            if speaker in ("sakura", "kero") and line:
                surface_id, was_invalid = _validate_surface(item.get("surface"), speaker, profile)
                if was_invalid:
                    invalid_surfaces += 1
                parsed.append(DialogueBeat(speaker, line, surface_id))
        if parsed:
            return parsed, invalid_surfaces
    except (json.JSONDecodeError, AttributeError, TypeError):
        pass

    fallback: List[DialogueBeat] = []
    for line in text.splitlines():
        if ":" in line:
            sp, body = line.split(":", 1)
            sp_norm = sp.strip().lower()
            body_norm = body.strip()
            if profile is not None and not profile.has_kero and sp_norm == "kero":
                continue
            if sp_norm in ("sakura", "kero") and body_norm:
                default_id = profile.default_surface(sp_norm) if profile is not None else None
                fallback.append(DialogueBeat(sp_norm, body_norm, default_id))
    return fallback, invalid_surfaces


def resolve_ghost_path(ghost_arg: str, manifest_path: Optional[str]) -> Path:
    direct = Path(ghost_arg)
    if direct.exists() or not manifest_path:
        return direct
    manifest = json.loads(Path(manifest_path).read_text(encoding="utf-8"))
    root_hint = Path(manifest.get("sourceRootHint", ""))
    query = ghost_arg.lower()
    for row in manifest.get("rows", []):
        title = str(row.get("title", ""))
        rel = str(row.get("relativePath", ""))
        sha = str(row.get("sha256", ""))
        if (
            query == title.lower()
            or query == rel.lower()
            or (sha and sha.lower().startswith(query))
            or query in title.lower()
        ):
            candidate = root_hint / rel
            if candidate.exists():
                return candidate
    raise FileNotFoundError(f"Could not resolve ghost '{ghost_arg}' via manifest {manifest_path}")


MIN_BEAT_HOLD_MS = 1200
MAX_BEAT_HOLD_MS = 3500
MS_PER_CHAR = 65

EMOTION_TOPICS: Tuple[str, ...] = (
    "discovering a wonderful surprise treat (happy, excited)",
    "complaining about a minor annoyance or being interrupted (mildly annoyed, grumpy)",
    "yawning and feeling super drowsy right now (sleepy, tired)",
    "hearing a sudden unexpected sound nearby (startled, surprised)",
    "getting complimented unexpectedly (shy, embarrassed, flustered)",
)


def compute_beat_hold_ms(text: str, min_hold_ms: int = MIN_BEAT_HOLD_MS) -> int:
    """Compute a human-readable hold time so expressions never flash too quickly."""
    floor_ms = max(400, min_hold_ms)
    estimated = len(text.strip()) * MS_PER_CHAR
    return max(floor_ms, min(MAX_BEAT_HOLD_MS, estimated))


def escape_sakurascript_text(text: str) -> str:
    return (
        text.replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("[", "\\[")
        .replace("]", "\\]")
    )


def compile_beats_to_sakurascript(
    beats: Sequence[DialogueBeat],
    min_hold_ms: int = MIN_BEAT_HOLD_MS,
) -> str:
    parts: List[str] = []
    for idx, beat in enumerate(beats):
        scope = "\\0" if beat.speaker == "sakura" else "\\1"
        surf = f"\\s[{beat.surface}]" if beat.surface is not None else ""
        parts.append(f"{scope}{surf}{escape_sakurascript_text(beat.text)}")
        hold_ms = compute_beat_hold_ms(beat.text, min_hold_ms=min_hold_ms)
        if idx < len(beats) - 1:
            parts.append(f"\\_w[{hold_ms}]")
        else:
            parts.append(f"\\_w[{hold_ms}]\\e")
    return "".join(parts)


def load_surface_images(ghost_path: Path, surface_ids: Set[int]) -> Dict[int, str]:
    """Load base64 data URIs for the requested surface PNGs from the ghost's primary shell."""
    if not surface_ids:
        return {}
    images: Dict[int, str] = {}
    if ghost_path.is_file():
        with zipfile.ZipFile(ghost_path, "r") as zf:
            names = [n.replace("\\", "/").lstrip("/") for n in zf.namelist() if not n.endswith("/")]
            prefix = ""
            if not any(n.lower() == "ghost/master/descript.txt" for n in names):
                nested = next(
                    (n for n in names if n.lower().endswith("/ghost/master/descript.txt")), None
                )
                if nested:
                    prefix = nested.split("ghost/master/", 1)[0]
            rel_names = [
                n[len(prefix) :] if prefix else n
                for n in names
                if not prefix or n.startswith(prefix)
            ]
            shell_prefix = _resolve_archive_shell_prefix(rel_names)
            if not shell_prefix:
                return {}
            for info in sorted(zf.infolist(), key=lambda x: x.filename):
                if info.is_dir():
                    continue
                norm = info.filename.replace("\\", "/").lstrip("/")
                if prefix and not norm.startswith(prefix):
                    continue
                rel = norm[len(prefix) :] if prefix else norm
                lower = rel.lower()
                if lower.startswith(shell_prefix) and "/" not in lower[len(shell_prefix) :]:
                    m = SURFACE_PATTERN.match(Path(rel).name)
                    if m:
                        sid = int(m.group(1))
                        if sid in surface_ids and sid not in images and info.file_size <= 5 * 1024 * 1024:
                            b64 = base64.b64encode(zf.read(info)).decode("ascii")
                            images[sid] = f"data:image/png;base64,{b64}"
    elif ghost_path.is_dir():
        shell_dir = ghost_path / "shell" / "master"
        if not shell_dir.is_dir():
            shell_root = ghost_path / "shell"
            if shell_root.is_dir():
                shell_dir = next(
                    (c for c in sorted(shell_root.iterdir(), key=lambda p: p.name.lower()) if c.is_dir()),
                    shell_dir,
                )
        if shell_dir.is_dir():
            for child in sorted(shell_dir.iterdir(), key=lambda p: p.name.lower()):
                if child.is_file():
                    m = SURFACE_PATTERN.match(child.name)
                    if m:
                        sid = int(m.group(1))
                        if sid in surface_ids and sid not in images and child.stat().st_size <= 5 * 1024 * 1024:
                            b64 = base64.b64encode(child.read_bytes()).decode("ascii")
                            images[sid] = f"data:image/png;base64,{b64}"
    return images


def render_html_contact_sheet(
    profile: GhostPersonaProfile,
    model: str,
    turns_data: Sequence[dict],
    surface_images: Dict[int, str],
    duplicate_count: int,
    invalid_surfaces: int,
    min_hold_ms: int,
) -> str:
    sakura_used = sorted({b.surface for t in turns_data for b in t["beats"] if b.speaker == "sakura" and b.surface is not None})
    kero_used = sorted({b.surface for t in turns_data for b in t["beats"] if b.speaker == "kero" and b.surface is not None})

    def img_tag(sid: Optional[int]) -> str:
        if sid is not None and sid in surface_images:
            return f'<img src="{surface_images[sid]}" alt="surface {sid}" class="sprite" />'
        label = f"s={sid}" if sid is not None else "no surface"
        return f'<div class="sprite missing">{html.escape(label)}</div>'

    def palette_html(title: str, hints: Sequence[SurfaceHint]) -> str:
        if not hints:
            return ""
        cards = []
        for h in hints:
            desc = h.label or h.sample_text or ""
            cards.append(
                f'<div class="pcard">{img_tag(h.id)}'
                f'<div class="pid">s={h.id} (n={h.count})</div>'
                f'<div class="pdesc">{html.escape(desc)}</div></div>'
            )
        return f"<h3>{html.escape(title)}</h3><div class=\"palette\">{''.join(cards)}</div>"

    turn_cards = []
    for idx, t in enumerate(turns_data, start=1):
        topic = t.get("topic") or "open"
        elapsed = t.get("elapsed_ms", 0.0)
        beats: Sequence[DialogueBeat] = t["beats"]
        script = t["script"]
        beat_rows = []
        for b in beats:
            hold_ms = compute_beat_hold_ms(b.text, min_hold_ms=min_hold_ms)
            sp_name = profile.sakura_name if b.speaker == "sakura" else profile.kero_name
            surf_badge = f"s={b.surface}" if b.surface is not None else "s=none"
            beat_rows.append(
                f'<div class="beat {html.escape(b.speaker)}">'
                f'{img_tag(b.surface)}'
                f'<div class="bubble">'
                f'<div class="meta"><strong>{html.escape(sp_name)}</strong> '
                f'<span class="tag">{html.escape(b.speaker)}</span> '
                f'<span class="tag">{html.escape(surf_badge)}</span> '
                f'<span class="tag hold">hold {hold_ms / 1000.0:.2f}s</span></div>'
                f'<div class="text">{html.escape(b.text)}</div>'
                f"</div></div>"
            )
        turn_cards.append(
            f'<section class="turn">'
            f'<h2>Turn {idx} <span class="topic">[{html.escape(topic)}]</span> '
            f'<span class="latency">{elapsed:.0f} ms</span></h2>'
            f'<div class="beats">{"".join(beat_rows)}</div>'
            f'<details><summary>Compiled SakuraScript (with min {min_hold_ms}ms hold)</summary>'
            f'<pre>{html.escape(script)}</pre></details>'
            f"</section>"
        )

    return f"""<!doctype html>
<html lang="ja">
<head>
<meta charset="utf-8" />
<title>Expression Contact Sheet — {html.escape(profile.ghost_name)}</title>
<style>
  body {{ font-family: system-ui, -apple-system, "Segoe UI", sans-serif; margin: 24px; background: #f6f4ef; color: #222; }}
  h1 {{ margin: 0 0 8px; }}
  .summary {{ background: #fff; padding: 12px 16px; border-radius: 10px; border: 1px solid #ddd; margin-bottom: 20px; display: flex; flex-wrap: wrap; gap: 16px; }}
  .palette {{ display: flex; flex-wrap: wrap; gap: 10px; margin-bottom: 20px; }}
  .pcard {{ background: #fff; border: 1px solid #ddd; border-radius: 8px; padding: 8px; width: 130px; text-align: center; }}
  .pcard .sprite {{ height: 110px; max-width: 110px; object-fit: contain; }}
  .pid {{ font-weight: 600; font-size: 12px; margin-top: 4px; }}
  .pdesc {{ font-size: 11px; color: #555; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }}
  .turn {{ background: #fff; border: 1px solid #ddd; border-radius: 10px; padding: 14px 16px; margin-bottom: 16px; }}
  .turn h2 {{ margin: 0 0 12px; font-size: 16px; }}
  .topic {{ font-weight: 400; color: #555; }}
  .latency {{ float: right; font-size: 12px; color: #666; font-weight: 400; }}
  .beats {{ display: flex; flex-direction: column; gap: 10px; }}
  .beat {{ display: flex; align-items: flex-start; gap: 12px; padding: 8px; border-radius: 8px; background: #faf8f4; }}
  .beat.kero {{ background: #f1f6fa; }}
  .beat .sprite {{ height: 120px; max-width: 120px; object-fit: contain; flex-shrink: 0; background: repeating-conic-gradient(#eee 0% 25%, #fff 0% 50%) 50% / 12px 12px; border-radius: 6px; }}
  .sprite.missing {{ display: flex; align-items: center; justify-content: center; width: 96px; height: 96px; font-size: 12px; color: #888; border: 1px dashed #ccc; }}
  .bubble {{ flex: 1; }}
  .meta {{ font-size: 12px; margin-bottom: 6px; display: flex; gap: 6px; align-items: center; flex-wrap: wrap; }}
  .tag {{ background: #e8e4dc; padding: 2px 6px; border-radius: 4px; font-family: ui-monospace, monospace; font-size: 11px; }}
  .tag.hold {{ background: #d9efe2; color: #195c34; }}
  .text {{ font-size: 15px; line-height: 1.5; }}
  details {{ margin-top: 10px; font-size: 12px; color: #555; }}
  pre {{ background: #222; color: #eee; padding: 8px 10px; border-radius: 6px; overflow-x: auto; white-space: pre-wrap; }}
</style>
</head>
<body>
  <h1>{html.escape(profile.ghost_name)} — Expression Contact Sheet</h1>
  <div class="summary">
    <div><strong>Model:</strong> {html.escape(model)}</div>
    <div><strong>Sakura:</strong> {html.escape(profile.sakura_name)} (used: {sakura_used})</div>
    <div><strong>Kero:</strong> {html.escape(profile.kero_name) if profile.has_kero else "none (solo)"} (used: {kero_used})</div>
    <div><strong>Min hold:</strong> {min_hold_ms} ms</div>
    <div><strong>Duplicates:</strong> {duplicate_count}</div>
    <div><strong>Invalid surfaces:</strong> {invalid_surfaces}</div>
  </div>
  {palette_html(f"Sakura Palette ({profile.sakura_name})", profile.sakura_surfaces)}
  {palette_html(f"Kero Palette ({profile.kero_name})", profile.kero_surfaces) if profile.has_kero else ""}
  {"".join(turn_cards)}
</body>
</html>
"""


def main(argv: Optional[Sequence[str]] = None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    if hasattr(sys.stderr, "reconfigure"):
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")

    parser = argparse.ArgumentParser(description="Evaluate ghost persona extraction with LM Studio.")
    parser.add_argument("--ghost", required=True, help="Path or manifest query for .nar/.zip or ghost dir")
    parser.add_argument("--manifest", default=None, help="Optional extra-corpus-manifest.json for lookup")
    parser.add_argument("--base-url", default="http://localhost:1234/v1", help="OpenAI-compatible base URL")
    parser.add_argument("--model", default="local-model", help="Model ID to pass in chat/completions")
    parser.add_argument("--turns", type=int, default=5, help="Number of banter turns to generate")
    parser.add_argument("--max-samples", type=int, default=8, help="Max dialogue examples in prompt prefix")
    parser.add_argument("--temperature", type=float, default=0.8, help="Sampling temperature")
    parser.add_argument("--topics", default=None, help="Pipe-separated custom topic seeds (e.g. 'tea|rain|sleep')")
    parser.add_argument("--emotion-topics", action="store_true", help="Use 5-emotion topic set to test expression switching")
    parser.add_argument("--no-topics", action="store_true", help="Disable per-turn topic seeding")
    parser.add_argument("--min-hold-ms", type=int, default=MIN_BEAT_HOLD_MS, help="Min hold time per beat in ms (default 1200)")
    parser.add_argument("--html-report", default=None, help="Optional path to write a visual HTML contact sheet")
    parser.add_argument("--no-system", action="store_true", help="Fold system prompt into user message")
    parser.add_argument("--dry-run", action="store_true", help="Print profile and JSON payload without HTTP calls")
    args = parser.parse_args(argv)

    topics: List[str] = []
    if not args.no_topics:
        if args.topics:
            topics = [t.strip() for t in args.topics.split("|") if t.strip()]
        elif args.emotion_topics:
            topics = list(EMOTION_TOPICS)
        else:
            topics = list(DEFAULT_TOPICS)

    ghost_path = resolve_ghost_path(args.ghost, args.manifest)
    profile = extract_persona(ghost_path, max_samples=args.max_samples)
    if not args.no_topics and not args.topics and not args.emotion_topics and not profile.has_kero:
        topics = list(SOLO_DEFAULT_TOPICS)
    prompt_prefix = profile.to_prompt_prefix(max_samples=args.max_samples)

    if args.dry_run:
        print("=== Extracted Persona Profile ===")
        print(prompt_prefix)
        print("\n=== Sample OpenAI Chat Completions Payload ===")
        payload = build_chat_payload(
            profile=profile,
            prompt_prefix=prompt_prefix,
            recent_lines=[],
            turn_index=0,
            model=args.model,
            temperature=args.temperature,
            no_system=args.no_system,
            topic=topics[0] if topics else None,
        )
        print(json.dumps(payload, ensure_ascii=False, indent=2))
        return 0

    endpoint = f"{args.base_url.rstrip('/')}/chat/completions"
    recent_lines: List[str] = []
    seen_normalized: Set[str] = set()
    duplicate_count = 0
    invalid_surfaces = 0
    turns_data: List[dict] = []
    for turn in range(max(1, args.turns)):
        topic = topics[turn % len(topics)] if topics else None
        payload = build_chat_payload(
            profile=profile,
            prompt_prefix=prompt_prefix,
            recent_lines=recent_lines,
            turn_index=turn,
            model=args.model,
            temperature=args.temperature,
            no_system=args.no_system,
            topic=topic,
        )
        req = urllib.request.Request(
            endpoint,
            data=json.dumps(payload).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        start = time.monotonic()
        try:
            with urllib.request.urlopen(req, timeout=60) as resp:
                resp_data = json.loads(resp.read().decode("utf-8"))
            content = resp_data["choices"][0]["message"]["content"]
        except (urllib.error.URLError, TimeoutError, json.JSONDecodeError, KeyError, IndexError, ValueError) as exc:
            print(f"Turn {turn + 1} failed: {exc}", file=sys.stderr)
            return 1
        elapsed_ms = (time.monotonic() - start) * 1000.0
        beats, turn_invalid = parse_generated_beats(content, profile=profile)
        invalid_surfaces += turn_invalid
        compiled_script = compile_beats_to_sakurascript(beats, min_hold_ms=args.min_hold_ms)
        turns_data.append(
            {
                "topic": topic,
                "elapsed_ms": elapsed_ms,
                "beats": beats,
                "script": compiled_script,
            }
        )
        topic_tag = f" [topic: {topic}]" if topic else ""
        print(f"--- Turn {turn + 1}{topic_tag} ({elapsed_ms:.0f} ms, {len(beats)} beats) ---")
        for beat in beats:
            surface_tag = f" s={beat.surface}" if beat.surface is not None else ""
            hold_ms = compute_beat_hold_ms(beat.text, min_hold_ms=args.min_hold_ms)
            print(f"  [{beat.speaker}{surface_tag} hold={hold_ms}ms] {beat.text}")
            norm_key = beat.text.strip().lower()
            if norm_key in seen_normalized:
                duplicate_count += 1
            seen_normalized.add(norm_key)
            recent_lines.append(f"{beat.speaker}: {beat.text}")
        recent_lines = recent_lines[-12:]
    print(f"=== Summary: {args.turns} turns, {duplicate_count} duplicate beats, {invalid_surfaces} invalid surfaces ===")
    if args.html_report:
        needed_ids: Set[int] = set()
        for h in profile.sakura_surfaces:
            needed_ids.add(h.id)
        for h in profile.kero_surfaces:
            needed_ids.add(h.id)
        for t in turns_data:
            for b in t["beats"]:
                if b.surface is not None:
                    needed_ids.add(b.surface)
        images = load_surface_images(ghost_path, needed_ids)
        report_html = render_html_contact_sheet(
            profile=profile,
            model=args.model,
            turns_data=turns_data,
            surface_images=images,
            duplicate_count=duplicate_count,
            invalid_surfaces=invalid_surfaces,
            min_hold_ms=args.min_hold_ms,
        )
        out_path = Path(args.html_report)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(report_html, encoding="utf-8")
        print(f"Wrote visual contact sheet to {out_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
