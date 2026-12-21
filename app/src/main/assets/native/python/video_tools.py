"""视频处理辅助工具（WMobileAgent 内置）。

依赖：内置 ffmpeg / ffprobe（PATH 中可直接调用）、imageio、numpy、Pillow。

典型用途（AI 理解视频）：
    import video_tools
    info = video_tools.probe("demo.mp4")
    video_tools.contact_sheet("demo.mp4", "demo_sheet.jpg", count=12, cols=4)
    # 然后用 read_image 查看 demo_sheet.jpg

也可以按时间点抽帧：
    frames = video_tools.extract_frames("demo.mp4", "frames", timestamps=[0.5, 2.0, 5.0])
"""

from __future__ import annotations

import json
import math
import os
import shutil
import subprocess
import tempfile
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont


class VideoToolError(RuntimeError):
    """视频处理失败。"""


def ffmpeg_exe() -> str:
    return (
        os.environ.get("WMOBILE_FFMPEG_EXE")
        or os.environ.get("IMAGEIO_FFMPEG_EXE")
        or shutil.which("ffmpeg")
        or "ffmpeg"
    )


def ffprobe_exe() -> str:
    return (
        os.environ.get("WMOBILE_FFPROBE_EXE")
        or shutil.which("ffprobe")
        or "ffprobe"
    )


def _run(cmd, timeout=None, input_bytes=None):
    try:
        proc = subprocess.run(
            [str(c) for c in cmd],
            input=input_bytes,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=timeout,
            check=False,
        )
    except FileNotFoundError as exc:
        raise VideoToolError("找不到视频处理程序：%s" % cmd[0]) from exc
    except subprocess.TimeoutExpired as exc:
        raise VideoToolError("视频处理超时（%s 秒）：%s" % (timeout, cmd[0])) from exc
    if proc.returncode != 0:
        stderr = proc.stderr.decode("utf-8", "replace").strip()
        if len(stderr) > 3000:
            stderr = "…" + stderr[-3000:]
        raise VideoToolError(
            "%s 失败（exit=%d）：%s" % (Path(str(cmd[0])).name, proc.returncode, stderr)
        )
    return proc


def _parse_float(value):
    try:
        return float(value)
    except (TypeError, ValueError):
        return None


def _parse_int(value):
    try:
        return int(float(value))
    except (TypeError, ValueError):
        return None


def _parse_fps(value):
    if not value or "/" not in str(value):
        return _parse_float(value)
    num, den = str(value).split("/", 1)
    try:
        n, d = float(num), float(den)
        return n / d if d else None
    except (TypeError, ValueError, ZeroDivisionError):
        return None


def probe(path, timeout=30) -> dict:
    """返回视频/音频文件的时长、尺寸、编码等元数据（dict）。"""
    src = str(path)
    if not Path(src).is_file():
        raise VideoToolError("文件不存在：%s" % src)
    proc = _run(
        [
            ffprobe_exe(),
            "-v",
            "error",
            "-print_format",
            "json",
            "-show_format",
            "-show_streams",
            src,
        ],
        timeout=timeout,
    )
    data = json.loads(proc.stdout.decode("utf-8", "replace") or "{}")
    fmt = data.get("format") or {}
    streams = []
    for raw in data.get("streams") or []:
        item = {}
        for key in (
            "index",
            "codec_type",
            "codec_name",
            "width",
            "height",
            "r_frame_rate",
            "avg_frame_rate",
            "duration",
            "bit_rate",
            "sample_rate",
            "channels",
        ):
            if raw.get(key) is not None:
                item[key] = raw[key]
        index = _parse_int(item.get("index"))
        if index is not None:
            item["index"] = index
        for key in ("width", "height", "bit_rate", "sample_rate", "channels"):
            if key in item:
                parsed = _parse_int(item[key])
                if parsed is not None:
                    item[key] = parsed
        for key in ("duration",):
            if key in item:
                parsed = _parse_float(item[key])
                if parsed is not None:
                    item[key] = parsed
        for key in ("r_frame_rate", "avg_frame_rate"):
            if key in item:
                item[key] = _parse_fps(item[key])
        streams.append(item)
    duration = _parse_float(fmt.get("duration"))
    if duration is None:
        candidates = [s.get("duration") for s in streams if isinstance(s.get("duration"), (int, float))]
        duration = max(candidates) if candidates else None
    result = {
        "path": src,
        "duration": duration,
        "format_name": fmt.get("format_name"),
        "size": _parse_int(fmt.get("size")),
        "bit_rate": _parse_int(fmt.get("bit_rate")),
        "streams": streams,
    }
    video_stream = next((s for s in streams if s.get("codec_type") == "video"), None)
    audio_stream = next((s for s in streams if s.get("codec_type") == "audio"), None)
    if video_stream:
        result["video"] = video_stream
        result["width"] = video_stream.get("width")
        result["height"] = video_stream.get("height")
        result["video_codec"] = video_stream.get("codec_name")
        result["fps"] = video_stream.get("avg_frame_rate") or video_stream.get("r_frame_rate")
    if audio_stream:
        result["audio"] = audio_stream
        result["audio_codec"] = audio_stream.get("codec_name")
    return result


def _format_timestamp(seconds: float) -> str:
    seconds = max(0.0, float(seconds))
    hours, rem = divmod(seconds, 3600)
    minutes, secs = divmod(rem, 60)
    if hours >= 1:
        return "%d:%02d:%05.2f" % (int(hours), int(minutes), secs)
    return "%02d:%05.2f" % (int(minutes), secs)


def _coerce_rgb_image(item):
    if isinstance(item, Image.Image):
        return item.convert("RGB").copy()
    if isinstance(item, (str, os.PathLike)):
        with Image.open(item) as im:
            return im.convert("RGB").copy()
    try:
        return Image.fromarray(item).convert("RGB")
    except Exception as exc:
        raise VideoToolError("不支持的图片输入：%r" % (type(item).__name__,)) from exc



def _run_with_video_encoder(build_cmd, timeout):
    """优先 libx264；若运行环境无法执行其 SIMD 指令则回退到内置 mpeg4 编码器。"""
    try:
        _run(build_cmd(True), timeout=timeout)
    except VideoToolError as first_error:
        try:
            _run(build_cmd(False), timeout=timeout)
        except VideoToolError as second_error:
            raise VideoToolError("%s；回退 mpeg4 编码也失败：%s" % (first_error, second_error)) from second_error


def extract_frames(
    video,
    out_dir,
    count=9,
    *,
    timestamps=None,
    start=0.0,
    end=None,
    width=640,
    image_format="jpg",
    prefix="frame",
    quality=2,
    timeout=120,
) -> list:
    """从视频抽取帧。

    - 未提供 timestamps 时，在 [start, end) 内均匀取 count 个时间点（默认各段中点）。
    - 返回列表：[{"path": "...", "timestamp": 1.23}, ...]。
    - width<=0 表示保持原始尺寸；image_format 支持 jpg / png。
    """
    src = str(video)
    if not Path(src).is_file():
        raise VideoToolError("视频不存在：%s" % src)
    info = None
    if timestamps is None or end is None:
        info = probe(src, timeout=min(timeout, 60) if timeout else 30)
    if timestamps is not None:
        selected = [float(t) for t in timestamps]
        if not selected:
            raise VideoToolError("timestamps 不能为空")
        if any(t < 0 or not math.isfinite(t) for t in selected):
            raise VideoToolError("timestamps 必须是非负数字")
    else:
        count = int(count)
        if count <= 0 or count > 500:
            raise VideoToolError("count 必须在 1～500 之间")
        total = info.get("duration") if info else None
        if total is None or total <= 0:
            raise VideoToolError("无法获取视频时长，请显式传入 timestamps")
        start_f = max(0.0, float(start or 0.0))
        end_f = float(end) if end is not None else total
        end_f = min(end_f, total)
        if end_f <= start_f:
            raise VideoToolError("end 必须大于 start，且不超过视频时长 %.3fs" % total)
        span = end_f - start_f
        selected = [start_f + (i + 0.5) * span / count for i in range(count)]
    raw_format = str(image_format).lower()
    if raw_format in ("jpg", "jpeg"):
        fmt = "jpg"
    elif raw_format == "png":
        fmt = "png"
    else:
        raise VideoToolError("image_format 仅支持 jpg / png")
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    results = []
    for index, ts in enumerate(selected, 1):
        target = out / ("%s_%03d.%s" % (prefix, index, fmt))
        cmd = [
            ffmpeg_exe(),
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-ss",
            "%.3f" % ts,
            "-i",
            src,
            "-frames:v",
            "1",
        ]
        if width is not None and int(width) > 0:
            cmd += ["-vf", "scale=%d:-2" % int(width)]
        if fmt == "jpg":
            cmd += ["-q:v", str(int(quality))]
        cmd.append(str(target))
        _run(cmd, timeout=timeout)
        if not target.is_file() or target.stat().st_size <= 0:
            raise VideoToolError("抽取帧失败（时间 %.3fs）：%s" % (ts, target))
        results.append({"path": str(target), "timestamp": round(ts, 3)})
    return results


def grid_images(
    images,
    output,
    cols=4,
    *,
    cell_width=320,
    labels=None,
    padding=8,
    label_height=26,
    background=(18, 20, 26),
    foreground=(240, 244, 255),
    quality=85,
) -> str:
    """将多张图片排成网格拼图（contact sheet），可带文字标签。"""
    items = list(images)
    if not items:
        raise VideoToolError("images 不能为空")
    cols = int(cols)
    if cols <= 0:
        raise VideoToolError("cols 必须大于 0")
    cell_width = int(cell_width)
    if cell_width <= 0:
        raise VideoToolError("cell_width 必须大于 0")
    if labels is not None:
        labels = [str(x) for x in labels]
        if len(labels) != len(items):
            raise VideoToolError("labels 数量必须与 images 一致")
    rendered = []
    for item in items:
        img = _coerce_rgb_image(item)
        width, height = img.size
        if width != cell_width:
            new_height = max(1, int(round(height * cell_width / float(width))))
            img = img.resize((cell_width, new_height), Image.Resampling.LANCZOS)
        rendered.append(img)
    cell_height = max(img.size[1] for img in rendered)
    has_label = labels is not None
    label_h = int(label_height) if has_label else 0
    rows = int(math.ceil(len(rendered) / float(cols)))
    pad = int(padding)
    canvas_w = pad + cols * (cell_width + pad)
    canvas_h = pad + rows * (cell_height + label_h + pad)
    canvas = Image.new("RGB", (canvas_w, canvas_h), tuple(background))
    draw = ImageDraw.Draw(canvas)
    try:
        font = ImageFont.load_default(size=16)
    except Exception:
        font = ImageFont.load_default()
    for index, img in enumerate(rendered):
        row, col = divmod(index, cols)
        x = pad + col * (cell_width + pad)
        y = pad + row * (cell_height + label_h + pad)
        y_img = y + (cell_height - img.size[1]) // 2
        canvas.paste(img, (x, y_img))
        if has_label:
            draw.text((x + 4, y + cell_height + 4), labels[index], fill=tuple(foreground), font=font)
    out = Path(output)
    out.parent.mkdir(parents=True, exist_ok=True)
    ext = out.suffix.lower()
    if ext in (".jpg", ".jpeg"):
        canvas.save(out, "JPEG", quality=int(quality), optimize=True)
    else:
        canvas.save(out)
    return str(out)


def contact_sheet(
    video,
    output,
    count=12,
    cols=4,
    *,
    timestamps=None,
    start=0.0,
    end=None,
    width=320,
    padding=8,
    label_height=26,
    background=(18, 20, 26),
    foreground=(240, 244, 255),
    quality=85,
    timeout=180,
) -> str:
    """把视频的若干帧拼成带时间戳标签的网格图，供 read_image 查看理解。"""
    with tempfile.TemporaryDirectory(prefix="wmobile_video_") as tmp:
        frames = extract_frames(
            video,
            tmp,
            count=count,
            timestamps=timestamps,
            start=start,
            end=end,
            width=width,
            image_format="jpg",
            timeout=timeout,
        )
        labels = [_format_timestamp(item["timestamp"]) for item in frames] if timestamps is not None or count else None
        return grid_images(
            [item["path"] for item in frames],
            output,
            cols=cols,
            cell_width=width,
            labels=labels,
            padding=padding,
            label_height=label_height,
            background=background,
            foreground=foreground,
            quality=quality,
        )


def images_to_video(
    images,
    output,
    fps=30,
    *,
    size=None,
    width=None,
    crf=23,
    preset="veryfast",
    timeout=300,
) -> str:
    """把图片序列合成为 MP4 视频（H.264 / yuv420p）。"""
    paths = list(images)
    if not paths:
        raise VideoToolError("images 不能为空")
    fps_val = float(fps)
    if fps_val <= 0:
        raise VideoToolError("fps 必须大于 0")
    out = Path(output)
    out.parent.mkdir(parents=True, exist_ok=True)
    target_size = None
    if size is not None:
        target_size = (int(size[0]), int(size[1]))
    elif width is not None and int(width) > 0:
        first = _coerce_rgb_image(paths[0])
        w = int(width)
        h = max(1, int(round(first.size[1] * w / float(first.size[0]))))
        target_size = (w, h)
    with tempfile.TemporaryDirectory(prefix="wmobile_frames_") as tmp:
        tmp_dir = Path(tmp)
        first_w = first_h = None
        for index, item in enumerate(paths, 1):
            img = _coerce_rgb_image(item)
            if target_size is not None:
                img = img.resize(target_size, Image.Resampling.LANCZOS)
            if first_w is None:
                first_w, first_h = img.size
                if first_w % 2:
                    first_w -= 1
                if first_h % 2:
                    first_h -= 1
                if first_w <= 0 or first_h <= 0:
                    raise VideoToolError("图片尺寸无效")
            if img.size != (first_w, first_h):
                img = img.resize((first_w, first_h), Image.Resampling.LANCZOS)
            img.save(tmp_dir / ("frame_%06d.png" % index), "PNG")
        def build_cmd(use_x264):
            cmd = [
                ffmpeg_exe(),
                "-hide_banner",
                "-loglevel",
                "error",
                "-y",
                "-framerate",
                ("%.6f" % fps_val).rstrip("0").rstrip("."),
                "-i",
                str(tmp_dir / "frame_%06d.png"),
            ]
            if use_x264:
                cmd += ["-c:v", "libx264", "-preset", str(preset), "-crf", str(crf)]
            else:
                cmd += ["-c:v", "mpeg4", "-q:v", "3"]
            cmd += ["-pix_fmt", "yuv420p", "-movflags", "+faststart", str(out)]
            return cmd

        _run_with_video_encoder(build_cmd, timeout=timeout)
    if not out.is_file() or out.stat().st_size <= 0:
        raise VideoToolError("合成视频失败：%s" % out)
    return str(out)


def trim(
    video,
    output,
    start=0.0,
    duration=None,
    *,
    end=None,
    copy=False,
    crf=23,
    preset="veryfast",
    timeout=300,
) -> str:
    """裁剪视频片段（输出到 output）；copy=True 时尽量无损流复制。"""
    src = str(video)
    if not Path(src).is_file():
        raise VideoToolError("视频不存在：%s" % src)
    start_f = max(0.0, float(start or 0.0))
    if duration is not None and end is not None:
        raise VideoToolError("duration 和 end 不能同时指定")
    dur = None
    if end is not None:
        dur = float(end) - start_f
    elif duration is not None:
        dur = float(duration)
    if dur is not None and dur <= 0:
        raise VideoToolError("裁剪时长必须大于 0")
    out = Path(output)
    out.parent.mkdir(parents=True, exist_ok=True)
    cmd = [ffmpeg_exe(), "-hide_banner", "-loglevel", "error", "-y", "-ss", "%.3f" % start_f, "-i", src]
    if dur is not None:
        cmd += ["-t", "%.3f" % dur]
    if copy:
        cmd += ["-c", "copy", "-avoid_negative_ts", "make_zero", str(out)]
        _run(cmd, timeout=timeout)
    else:
        base_cmd = list(cmd)

        def build_cmd(use_x264):
            retry = list(base_cmd) + ["-vf", "scale=trunc(iw/2)*2:trunc(ih/2)*2"]
            if use_x264:
                retry += ["-c:v", "libx264", "-preset", str(preset), "-crf", str(crf)]
            else:
                retry += ["-c:v", "mpeg4", "-q:v", "3"]
            retry += ["-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart", str(out)]
            return retry

        _run_with_video_encoder(build_cmd, timeout=timeout)
    return str(out)


def concat(videos, output, *, copy=True, crf=23, preset="veryfast", timeout=300) -> str:
    """按顺序拼接多个视频输出为一个视频。"""
    paths = [Path(v).resolve() for v in videos]
    if len(paths) < 2:
        raise VideoToolError("至少需要 2 个视频")
    for p in paths:
        if not p.is_file():
            raise VideoToolError("视频不存在：%s" % p)
    out = Path(output)
    out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="wmobile_concat_") as tmp:
        list_file = Path(tmp) / "concat.txt"
        lines = []
        for p in paths:
            escaped = str(p).replace("'", "'\\''")
            lines.append("file '%s'" % escaped)
        list_file.write_text("\n".join(lines) + "\n", encoding="utf-8")
        cmd = [
            ffmpeg_exe(),
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-f",
            "concat",
            "-safe",
            "0",
            "-i",
            str(list_file),
        ]
        if copy:
            cmd += ["-c", "copy", str(out)]
            _run(cmd, timeout=timeout)
        else:
            def build_cmd(use_x264):
                retry = list(cmd)
                if use_x264:
                    retry += ["-c:v", "libx264", "-preset", str(preset), "-crf", str(crf)]
                else:
                    retry += ["-c:v", "mpeg4", "-q:v", "3"]
                retry += ["-pix_fmt", "yuv420p", "-c:a", "aac", "-movflags", "+faststart", str(out)]
                return retry

            _run_with_video_encoder(build_cmd, timeout=timeout)
    return str(out)


__all__ = [
    "VideoToolError",
    "ffmpeg_exe",
    "ffprobe_exe",
    "probe",
    "extract_frames",
    "grid_images",
    "contact_sheet",
    "images_to_video",
    "compose_frames_to_video",
    "trim",
    "concat",
]

# 别名：把多帧/多图拼成视频
compose_frames_to_video = images_to_video
