package com.scoresync.service.render;

import com.scoresync.domain.*;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 渲染计划服务
 * 负责生成渲染计划，将视频按计分板变化点分段并预渲染每段的计分板图片
 */
@Service
public class RenderPlanService {

    /**
     * 比分牌在首个真实得分前提前显示的时长。
     * 提前一个短时间显示当前比分（0:0），避免得分瞬间比分牌才凭空出现。
     */
    private static final long FIRST_SCORE_LEAD_MS = 1_000L;

    private final Map<ScoreboardTemplate, ScoreboardTemplateRenderer> renderers;
    private final ScoreboardSnapshotService snapshotService;

    public RenderPlanService(List<ScoreboardTemplateRenderer> renderers,
                             ScoreboardSnapshotService snapshotService) {
        this.renderers = renderers.stream()
                .collect(Collectors.toMap(ScoreboardTemplateRenderer::template, Function.identity()));
        this.snapshotService = snapshotService;
    }

    /**
     * 创建渲染计划
     * 根据计分板cue生成若干渲染分段，每个分段对应一个PNG图片
     *
     * @param project 比赛项目
     * @param video   视频资源
     * @param cues    计分板cue列表
     * @param probe   视频探测结果
     * @param workDir 工作目录，用于存放分段图片
     * @return 渲染计划
     */
    public RenderPlan create(MatchProject project, VideoAsset video, List<ScoreboardCue> cues,
                             VideoProbeResult probe, Path workDir) {
        try {
            Files.createDirectories(workDir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建工作目录: " + workDir, e);
        }

        ScoreboardTemplateRenderer renderer = renderers.get(project.scoreboardTemplate());
        if (renderer == null) {
            throw new IllegalStateException("不支持的模板: " + project.scoreboardTemplate());
        }

        // 比分牌从首个真实得分前 1 秒开始显示；没有得分事件时全程不叠加比分牌
        Long firstScoreTimeMs = firstScoreTimeMs(cues);
        if (firstScoreTimeMs == null || firstScoreTimeMs >= probe.durationMs()) {
            return new RenderPlan(project, video, project.scoreboardTemplate(), List.of(), probe, workDir);
        }

        List<RenderPlan.Segment> segments = new ArrayList<>();
        long cursor = Math.max(0, firstScoreTimeMs - FIRST_SCORE_LEAD_MS);
        int index = 0;
        for (long boundary : boundaries(cues, probe.durationMs(), cursor)) {
            if (boundary == cursor) {
                continue;
            }
            long end = boundary;
            if (cursor >= probe.durationMs()) {
                break;
            }
            Path png = workDir.resolve(String.format("segment-%04d.png", index++));
            renderSegment(project, cues, renderer, probe, cursor, png);
            segments.add(new RenderPlan.Segment(cursor, end, png));
            cursor = boundary;
        }
        if (cursor < probe.durationMs()) {
            Path png = workDir.resolve(String.format("segment-%04d.png", index++));
            renderSegment(project, cues, renderer, probe, cursor, png);
            segments.add(new RenderPlan.Segment(cursor, probe.durationMs(), png));
        }

        padToUniformWidth(segments);

        return new RenderPlan(project, video, project.scoreboardTemplate(), segments, probe, workDir);
    }

    /**
     * 计算计分板变化的边界时间点
     * 只保留晚于起始时刻的边界，避免首分之前的空白区间产生分段
     *
     * @param cues      计分板cue列表
     * @param durationMs 视频时长（毫秒）
     * @param fromMs    分段起始时刻（毫秒）
     */
    private List<Long> boundaries(List<ScoreboardCue> cues, long durationMs, long fromMs) {
        List<Long> result = new ArrayList<>();
        for (ScoreboardCue cue : cues) {
            long t = Math.max(0, cue.startTimeMs());
            if (t > fromMs && t < durationMs && !result.contains(t)) {
                result.add(t);
            }
        }
        result.sort(Long::compareTo);
        result.add(durationMs);
        return result;
    }

    /**
     * 首个真实得分时刻
     * 只统计 sequenceNo 大于 0 的 cue，0 序号的初始 0:0 cue 不代表已经得分
     *
     * @param cues 计分板cue列表
     * @return 首个得分时刻（毫秒），没有得分事件时返回 null
     */
    private Long firstScoreTimeMs(List<ScoreboardCue> cues) {
        Long first = null;
        for (ScoreboardCue cue : cues) {
            if (cue.sequenceNo() <= 0) {
                continue;
            }
            long t = Math.max(0, cue.startTimeMs());
            if (first == null || t < first) {
                first = t;
            }
        }
        return first;
    }

    /**
     * 渲染单个分段的计分板图片
     */
    private void renderSegment(MatchProject project, List<ScoreboardCue> cues,
                               ScoreboardTemplateRenderer renderer, VideoProbeResult probe,
                               long timeMs, Path png) {
        ScoreboardSnapshot snapshot = snapshotService.at(
                project, cues, timeMs, probe.width(), probe.height());
        BufferedImage image = renderer.render(snapshot);
        writePng(image, png);
    }

    /**
     * 把所有分段图片补到同一画布宽度。
     * 比分牌宽度随可见局数变化（可见局数越多越宽），宽度变化会让 FFmpeg 的 overlay
     * 重建滤镜图，重建期间输出帧会丢掉比分牌。统一宽度后时间轴全程只有一种分辨率。
     * 比分牌内容左对齐，右侧补全透明像素不改变显示效果。
     */
    private void padToUniformWidth(List<RenderPlan.Segment> segments) {
        if (segments.size() < 2) {
            return;
        }
        List<BufferedImage> images = new ArrayList<>(segments.size());
        int width = 0;
        int height = 0;
        for (RenderPlan.Segment segment : segments) {
            BufferedImage image = readPng(segment.pngPath());
            images.add(image);
            width = Math.max(width, image.getWidth());
            height = Math.max(height, image.getHeight());
        }
        for (int i = 0; i < segments.size(); i++) {
            BufferedImage image = images.get(i);
            if (image.getWidth() == width && image.getHeight() == height) {
                continue;
            }
            BufferedImage canvas = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            Graphics2D graphics = canvas.createGraphics();
            graphics.drawImage(image, 0, 0, null);
            graphics.dispose();
            writePng(canvas, segments.get(i).pngPath());
        }
    }

    private BufferedImage readPng(Path png) {
        try {
            BufferedImage image = ImageIO.read(png.toFile());
            if (image == null) {
                throw new IllegalStateException("无法读取分段图片: " + png);
            }
            return image;
        } catch (IOException e) {
            throw new IllegalStateException("无法读取分段图片: " + png, e);
        }
    }

    private void writePng(BufferedImage image, Path png) {
        try {
            ImageIO.write(image, "png", png.toFile());
        } catch (IOException e) {
            throw new IllegalStateException("无法写入分段图片: " + png, e);
        }
    }
}
