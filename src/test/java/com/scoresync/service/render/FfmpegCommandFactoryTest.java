package com.scoresync.service.render;

import com.scoresync.config.AppProperties;
import com.scoresync.domain.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class FfmpegCommandFactoryTest {

    private final AppProperties appProperties = new AppProperties();
    private final FfmpegCommandFactory factory = new FfmpegCommandFactory(appProperties);
    private final ScoreboardSnapshotService snapshotService = new ScoreboardSnapshotService();
    private final RenderPlanService planService = new RenderPlanService(
            List.of(new ClassicScoreboardRenderer(), new ModernScoreboardRenderer()), snapshotService);

    @TempDir
    Path tempDir;

    private MatchProject project() {
        return new MatchProject(1L, "测试比赛", 1L, 5000L, "甲", "乙", 3,
                ScoreboardTemplate.CLASSIC, com.scoresync.domain.PlayerSide.A, false, Instant.now(), Instant.now());
    }

    private VideoAsset video() {
        return new VideoAsset(1L, null, "C:/data/test.mp4", "测试视频", 1000L, 0L,
                VideoOriginType.PICKED, Instant.now(), Instant.now());
    }

    private RenderPlan planWithSegments() throws Exception {
        VideoProbeResult probe = new VideoProbeResult(1920, 1080, 5_000, "30000/1001", true);
        RenderPlan plan = planService.create(project(), video(), List.of(
                new ScoreboardCue(0, 0, 1, 0, 0, 0, 0, false),
                new ScoreboardCue(1_000, 1, 1, 1, 0, 0, 0, false),
                new ScoreboardCue(2_000, 2, 1, 1, 1, 0, 0, false)
        ), probe, tempDir);
        return plan;
    }

    private RenderPlan planWithoutSegments() throws Exception {
        VideoProbeResult probe = new VideoProbeResult(1920, 1080, 5_000, "30000/1001", true);
        return planService.create(project(), video(), List.of(
                new ScoreboardCue(0, 0, 1, 0, 0, 0, 0, false)
        ), probe, tempDir);
    }

    @Test
    void writesH264AacCommandWithLeftBottomOverlay() throws Exception {
        RenderPlan plan = planWithSegments();
        Path workDir = Files.createDirectories(tempDir.resolve("cmd"));

        FfmpegCommand command = factory.create(plan, workDir);

        assertThat(command.arguments()).contains("-c:v", "libx264", "-c:a", "aac", "-map", "0:a?");
        assertThat(command.arguments()).contains("-crf", "18", "-threads", "2",
                "-filter_threads", "1", "-pix_fmt", "yuv420p",
                "-fps_mode", "passthrough", "-movflags", "+faststart", "-nostats");
        String filterContent = Files.readString(command.filterScript());
        assertThat(filterContent).contains("overlay=x=48:y=");
    }

    @Test
    void limitsOutputDurationToProbeDuration() throws Exception {
        RenderPlan plan = planWithSegments();
        Path workDir = Files.createDirectories(tempDir.resolve("cmd_dur"));

        FfmpegCommand command = factory.create(plan, workDir);

        List<String> args = command.arguments();
        int tIndex = args.indexOf("-t");
        assertThat(tIndex).isGreaterThan(-1);
        assertThat(args.get(tIndex + 1)).isEqualTo("5.000");
    }

    @Test
    void usesSingleConcatTimelineInsteadOfOneInputPerSegment() throws Exception {
        RenderPlan plan = planWithSegments();
        Path workDir = Files.createDirectories(tempDir.resolve("cmd2"));

        FfmpegCommand command = factory.create(plan, workDir);

        List<String> args = command.arguments();
        assertThat(args.stream().filter("-loop"::equals)).isEmpty();
        assertThat(args).contains("-f", "concat", "-safe", "0");
        assertThat(args.stream().filter("-i"::equals).count()).isEqualTo(2);

        String timeline = Files.readString(workDir.resolve("scoreboard-timeline.txt"));
        // 首个得分在 1000ms，比分牌提前 1 秒即从视频开头开始显示，时间轴没有前置透明段
        assertThat(timeline).doesNotContain("scoreboard-blank.png");
        assertThat(timeline).startsWith("file '");
        assertThat(timeline.split("\n")[0]).endsWith("segment-0000.png'");
        assertThat(timeline).contains("segment-0000.png", "segment-0001.png", "segment-0002.png");
        assertThat(timeline).contains("duration 1.000000", "duration 3.000000");
    }

    @Test
    void filterScriptOverlaysTimelineWithoutEnableExpression() throws Exception {
        RenderPlan plan = planWithSegments();
        Path workDir = Files.createDirectories(tempDir.resolve("cmd3"));

        FfmpegCommand command = factory.create(plan, workDir);
        String filterContent = Files.readString(command.filterScript());

        assertThat(filterContent).isEqualTo(
                "[1:v]fps=30000/1001:start_time=0[bar];[0:v][bar]overlay=x=48:y=924[scoreboard]\n");
        assertThat(filterContent).doesNotContain("enable=");
        assertThat(filterContent).contains("[scoreboard]");
    }

    @Test
    void timelineStartsWithTransparentPlaceholderBeforeFirstScore() throws Exception {
        Path planDir = Files.createDirectories(tempDir.resolve("plan_leading"));
        VideoProbeResult probe = new VideoProbeResult(1920, 1080, 5_000, "30000/1001", true);
        RenderPlan plan = planService.create(project(), video(), List.of(
                new ScoreboardCue(0, 0, 1, 0, 0, 0, 0, false),
                new ScoreboardCue(2_000, 1, 1, 1, 0, 0, 0, false),
                new ScoreboardCue(3_000, 2, 1, 1, 1, 0, 0, false)
        ), probe, planDir);
        Path workDir = Files.createDirectories(tempDir.resolve("cmd_leading"));

        FfmpegCommand command = factory.create(plan, workDir);
        String timeline = Files.readString(workDir.resolve("scoreboard-timeline.txt"));

        // 首个得分在 2000ms，比分牌提前 1 秒即从 1000ms 开始显示
        assertThat(plan.segments()).extracting(RenderPlan.Segment::startTimeMs)
                .containsExactly(1_000L, 2_000L, 3_000L);
        assertThat(timeline).startsWith("file '");
        assertThat(timeline.split("\n")[0]).endsWith("scoreboard-blank.png'");
        assertThat(timeline.split("\n")[1]).isEqualTo("duration 1.000000");
        assertThat(timeline.indexOf("scoreboard-blank.png"))
                .isLessThan(timeline.indexOf("segment-0000.png"));
    }

    @Test
    void blankPngMatchesFirstSegmentSize() throws Exception {
        RenderPlan plan = planWithSegments();
        Path workDir = Files.createDirectories(tempDir.resolve("cmd_blank"));

        factory.create(plan, workDir);

        BufferedImage blank = ImageIO.read(workDir.resolve("scoreboard-blank.png").toFile());
        BufferedImage first = ImageIO.read(plan.segments().get(0).pngPath().toFile());
        assertThat(blank.getWidth()).isEqualTo(first.getWidth());
        assertThat(blank.getHeight()).isEqualTo(first.getHeight());
    }

    @Test
    void planWithoutSegmentsKeepsOriginalVideoAndOutputMapping() throws Exception {
        RenderPlan plan = planWithoutSegments();
        Path workDir = Files.createDirectories(tempDir.resolve("cmd_none"));

        FfmpegCommand command = factory.create(plan, workDir);
        List<String> args = command.arguments();
        String filterContent = Files.readString(command.filterScript());

        assertThat(plan.segments()).isEmpty();
        assertThat(filterContent).contains("[0:v]null[scoreboard]");
        assertThat(filterContent).doesNotContain("overlay");
        assertThat(args.stream().filter("-loop"::equals).count()).isZero();
        assertThat(args).doesNotContain("-f", "concat");
        assertThat(args.stream().filter("-i"::equals).count()).isEqualTo(1);
        assertThat(workDir.resolve("scoreboard-timeline.txt")).doesNotExist();
        assertThat(args).contains("-map", "[scoreboard]", "-map", "0:a?", "-c:v", "libx264", "-t", "5.000");
    }

    @Test
    void temporaryOutputResidesInWorkDir() throws Exception {
        RenderPlan plan = planWithSegments();
        Path workDir = Files.createDirectories(tempDir.resolve("cmd4"));

        FfmpegCommand command = factory.create(plan, workDir);

        assertThat(command.temporaryOutput().getParent()).isEqualTo(workDir);
        assertThat(command.temporaryOutput().toString()).endsWith(".mp4");
    }

    @Test
    void overlayYPlacesBarAboveBottomMargin() throws Exception {
        RenderPlan plan = planWithSegments();
        Path workDir = Files.createDirectories(tempDir.resolve("cmd5"));

        FfmpegCommand command = factory.create(plan, workDir);
        String filterContent = Files.readString(command.filterScript());

        int frameHeight = 1080;
        int overlayHeight = RenderDimensions.barHeight(1920, frameHeight);
        int expectedY = frameHeight - 48 - overlayHeight;
        assertThat(filterContent).contains("overlay=x=48:y=" + expectedY);
    }
}
