package com.scoresync.service.render;

import com.scoresync.config.AppProperties;
import com.scoresync.domain.RenderPlan;
import com.scoresync.domain.VideoProbeResult;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * FFmpeg命令工厂
 * 根据渲染计划生成FFmpeg命令行参数和滤镜脚本
 * <p>
 * 比分牌图片通过 concat 解复用器合成单路时间轴输入，再用一层 overlay 叠加。
 * 早期实现为每个分段单独提供一个 {@code -loop 1} 图片输入并串联多层 overlay，
 * 分段多时（几十个得分事件）会同时打开同样数量的输入与滤镜实例，
 * 内存随分段数线性增长，在 8GB 机器上会被系统以 SIGKILL（退出码 137）终止。
 * 单路时间轴只保留一路图片解码与一层 overlay，内存占用与分段数无关。
 */
@Component
public class FfmpegCommandFactory {

    private static final String TIMELINE_FILE = "scoreboard-timeline.txt";
    private static final String BLANK_PNG = "scoreboard-blank.png";
    private static final String DEFAULT_FRAME_RATE = "30";

    private final AppProperties appProperties;

    public FfmpegCommandFactory(AppProperties appProperties) {
        this.appProperties = appProperties;
    }

    /**
     * 创建FFmpeg命令
     *
     * @param plan    渲染计划
     * @param workDir 工作目录
     * @return FFmpeg命令对象
     */
    public FfmpegCommand create(RenderPlan plan, Path workDir) {
        VideoProbeResult probe = plan.probe();
        int frameWidth = probe.width();
        int frameHeight = probe.height();

        int margin = (int) Math.round(frameWidth * 0.025);
        int overlayX = margin;
        int overlayHeight = RenderDimensions.barHeight(frameWidth, frameHeight);
        int overlayY = frameHeight - margin - overlayHeight;

        List<RenderPlan.Segment> segments = plan.segments();
        Path filterScript = workDir.resolve("overlay-filter.txt");
        Path timelineFile = workDir.resolve(TIMELINE_FILE);
        Path temporaryOutput = workDir.resolve("output.mp4");

        if (!segments.isEmpty()) {
            writeTimeline(timelineFile, workDir.resolve(BLANK_PNG), segments, probe.durationMs());
        }
        writeFilterScript(filterScript, !segments.isEmpty(), overlayX, overlayY,
                probe.frameRate());

        List<String> args = new ArrayList<>();
        args.add(appProperties.getRender().getFfmpegPath());
        args.add("-hide_banner");
        args.add("-y");
        args.add("-i");
        args.add(plan.video().absolutePath());

        if (!segments.isEmpty()) {
            args.add("-f");
            args.add("concat");
            args.add("-safe");
            args.add("0");
            args.add("-i");
            args.add(timelineFile.toString());
        }

        args.add("-filter_complex_script");
        args.add(filterScript.toString());
        args.add("-filter_threads");
        args.add(String.valueOf(appProperties.getRender().getMaxFilterThreads()));
        args.add("-map");
        args.add("[scoreboard]");
        args.add("-map");
        args.add("0:a?");
        args.add("-map_metadata");
        args.add("0");
        args.add("-map_chapters");
        args.add("0");

        args.add("-c:v");
        args.add("libx264");
        args.add("-preset");
        args.add(appProperties.getRender().getVideoPreset());
        args.add("-crf");
        args.add(String.valueOf(appProperties.getRender().getVideoCrf()));
        args.add("-threads");
        args.add(String.valueOf(appProperties.getRender().getMaxEncodingThreads()));
        args.add("-pix_fmt");
        args.add("yuv420p");
        args.add("-fps_mode");
        args.add("passthrough");
        args.add("-c:a");
        args.add("aac");
        args.add("-b:a");
        args.add(appProperties.getRender().getAudioBitrate());
        args.add("-movflags");
        args.add("+faststart");
        args.add("-t");
        args.add(seconds(probe.durationMs()));
        args.add("-progress");
        args.add("pipe:1");
        args.add("-nostats");
        args.add(temporaryOutput.toString());

        return new FfmpegCommand(args, filterScript, temporaryOutput);
    }

    /**
     * 生成FFmpeg滤镜脚本
     * 单路比分牌时间轴先补齐成恒定帧率，再与主视频做一次 overlay；没有分段时不叠加比分牌，
     * 但仍输出 [scoreboard] 标签保持输出映射不变
     */
    private void writeFilterScript(Path filterScript, boolean hasSegments,
                                   int overlayX, int overlayY, String frameRate) {
        String content;
        if (hasSegments) {
            // concat 时间轴里的图片帧只有 image2 默认的 1/25 秒时长，
            // overlay 在较大的时间空隙里会没有可用的比分牌帧，导致部分时段不显示。
            // fps 把稀疏时间轴补成恒定帧率，比分牌才能连续覆盖整段时间。
            content = "[1:v]fps=" + filterFrameRate(frameRate) + ":start_time=0[bar];"
                    + "[0:v][bar]overlay=x=" + overlayX + ":y=" + overlayY + "[scoreboard]\n";
        } else {
            content = "[0:v]null[scoreboard]\n";
        }
        writeTextFile(filterScript, content);
    }

    /**
     * ffprobe 的帧率字段可能为空或 0/0，此时退回 30fps
     */
    private String filterFrameRate(String frameRate) {
        if (frameRate == null) {
            return DEFAULT_FRAME_RATE;
        }
        String value = frameRate.trim();
        if (value.isEmpty() || value.startsWith("0/") || "N/A".equalsIgnoreCase(value)) {
            return DEFAULT_FRAME_RATE;
        }
        return value;
    }

    /**
     * 生成比分牌时间轴（concat 解复用器格式）
     * <p>
     * 每一段图片的 duration 等于该分段时长，分段之间的空隙以及首个得分前的区间
     * 用一张与首段同尺寸的全透明图片填充，因此时间轴从 0 开始且与主视频时间轴对齐，
     * overlay 不需要 enable 表达式即可在正确时刻切换比分牌。
     *
     * @param timelineFile concat 列表文件
     * @param blankPng     全透明占位图片
     * @param segments     按时间升序的分段列表
     * @param durationMs   视频总时长
     */
    private void writeTimeline(Path timelineFile, Path blankPng,
                               List<RenderPlan.Segment> segments, long durationMs) {
        writeBlankPng(blankPng, segments.get(0).pngPath());

        StringBuilder sb = new StringBuilder();
        long cursor = 0L;
        Path lastFile = blankPng;
        for (RenderPlan.Segment segment : segments) {
            long start = Math.max(cursor, segment.startTimeMs());
            if (start > cursor) {
                appendEntry(sb, blankPng, start - cursor);
                lastFile = blankPng;
            }
            long end = Math.max(start, segment.endTimeMs());
            if (end > start) {
                appendEntry(sb, segment.pngPath(), end - start);
                lastFile = segment.pngPath();
            }
            cursor = end;
        }
        if (durationMs > cursor) {
            appendEntry(sb, blankPng, durationMs - cursor);
            lastFile = blankPng;
        }
        // concat 解复用器要求最后一个文件再列一次，前一条 duration 才会生效
        appendFile(sb, lastFile);

        writeTextFile(timelineFile, sb.toString());
    }

    /**
     * 生成与首段图片同尺寸的全透明 PNG。
     * 尺寸一致可避免 overlay 在首次切换时重建滤镜图，否则开头几帧会被丢弃。
     */
    private void writeBlankPng(Path blankPng, Path firstSegmentPng) {
        try {
            BufferedImage source = ImageIO.read(firstSegmentPng.toFile());
            if (source == null) {
                throw new IllegalStateException("无法读取分段图片: " + firstSegmentPng);
            }
            BufferedImage blank = new BufferedImage(
                    source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_ARGB);
            Files.createDirectories(blankPng.getParent());
            if (!ImageIO.write(blank, "png", blankPng.toFile())) {
                throw new IllegalStateException("无法写入空白分段图片: " + blankPng);
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法生成空白分段图片: " + blankPng, e);
        }
    }

    private void appendEntry(StringBuilder sb, Path file, long durationMs) {
        appendFile(sb, file);
        sb.append("duration ").append(timelineSeconds(durationMs)).append('\n');
    }

    private void appendFile(StringBuilder sb, Path file) {
        sb.append("file '").append(concatPath(file)).append("'\n");
    }

    /**
     * concat 列表中的路径使用正斜杠，单引号按 ffmpeg 的转义规则写成 '\''
     */
    private String concatPath(Path file) {
        String normalized = file.toAbsolutePath().toString().replace('\\', '/');
        return normalized.replace("'", "'\\''");
    }

    private void writeTextFile(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new IllegalStateException("无法写入渲染文件: " + file, e);
        }
    }

    private String seconds(long ms) {
        return String.format("%.3f", ms / 1000.0);
    }

    private String timelineSeconds(long ms) {
        return String.format("%.6f", ms / 1000.0);
    }
}
