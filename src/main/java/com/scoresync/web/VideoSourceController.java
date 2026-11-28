package com.scoresync.web;

/**
 * 视频源管理控制器
 * 负责管理视频扫描目录和本地视频文件登记
 */

import com.scoresync.domain.VideoAsset;
import com.scoresync.domain.VideoBulkDeleteResult;
import com.scoresync.domain.VideoSource;
import com.scoresync.service.NativeFilePickerService;
import com.scoresync.service.VideoLibraryService;
import com.scoresync.support.DomainValidationException;
import com.scoresync.web.dto.CreateVideoSourceRequest;
import com.scoresync.web.dto.PageResponse;
import com.scoresync.web.dto.VideoSortDirection;
import com.scoresync.web.dto.VideoSortField;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.file.Path;
import java.util.List;

@RestController
@RequestMapping("/api")
public class VideoSourceController {

    private final VideoLibraryService videoLibraryService;
    private final NativeFilePickerService filePickerService;

    public VideoSourceController(VideoLibraryService videoLibraryService, NativeFilePickerService filePickerService) {
        this.videoLibraryService = videoLibraryService;
        this.filePickerService = filePickerService;
    }

    /**
     * 获取所有视频源列表
     */
    @GetMapping("/video-sources")
    public List<VideoSource> listSources() {
        return videoLibraryService.listSources();
    }

    /**
     * 添加新的视频扫描目录
     */
    @PostMapping("/video-sources")
    public ResponseEntity<VideoSource> addSource(@Valid @RequestBody CreateVideoSourceRequest request) {
        VideoSource source = videoLibraryService.addSource(request.rootPath());
        return ResponseEntity.status(HttpStatus.CREATED).body(source);
    }

    /**
     * 删除指定视频源（同时取消登记该目录下的所有视频）
     */
    @DeleteMapping("/video-sources/{id}")
    public ResponseEntity<Void> removeSource(@PathVariable long id) {
        videoLibraryService.removeSource(id);
        return ResponseEntity.noContent().build();
    }

    /**
     * 获取已登记的视频文件
     * 支持分页、按文件名搜索和按文件名/来源/修改时间排序
     */
    @GetMapping("/videos")
    public PageResponse<VideoAsset> listAssets(@RequestParam(defaultValue = "0") int page,
                                            @RequestParam(defaultValue = "10") int size,
                                            @RequestParam(required = false) String search,
                                            @RequestParam(required = false) String sortBy,
                                            @RequestParam(required = false) String sortDir) {
        VideoSortField sortField = null;
        if (sortBy != null && !sortBy.isBlank()) {
            sortField = VideoSortField.fromRequest(sortBy.trim());
            if (sortField == null) {
                throw new DomainValidationException("排序字段不合法");
            }
        }
        VideoSortDirection direction = VideoSortDirection.ASC;
        if (sortDir != null && !sortDir.isBlank()) {
            direction = VideoSortDirection.fromRequest(sortDir.trim());
            if (direction == null) {
                throw new DomainValidationException("排序方向不合法");
            }
        }
        if (sortField == null && (sortDir != null && !sortDir.isBlank())) {
            sortField = VideoSortField.FILE_NAME;
        }
        return videoLibraryService.listAssetsPage(page, size, search, sortField, direction);
    }

    /**
     * 扫描指定视频源目录，登记新发现的视频文件
     */
    @PostMapping("/video-sources/{id}/scan")
    public List<VideoAsset> scan(@PathVariable long id) {
        return videoLibraryService.scan(id);
    }

    /**
     * 从视频库移除指定的视频资产
     * 只删除登记记录，不会删除磁盘上的文件
     */
    @DeleteMapping("/videos/{id}")
    public ResponseEntity<Void> removeVideo(@PathVariable long id) {
        videoLibraryService.removeAsset(id);
        return ResponseEntity.noContent().build();
    }

    /**
     * 清空视频库
     * 仍在项目中使用中的视频不会被移除，会在结果中列出
     */
    @DeleteMapping("/videos")
    public VideoBulkDeleteResult removeAllVideos() {
        return videoLibraryService.removeAllAssets();
    }

    /**
     * 打开系统文件选择器，选择本地视频文件并登记
     */
    @PostMapping("/videos/pick-local")
    public ResponseEntity<VideoAsset> pickLocal() {
        Path path = filePickerService.chooseVideoFile()
                .orElseThrow(() -> new com.scoresync.support.DomainValidationException("未选择文件"));
        VideoAsset asset = videoLibraryService.registerPicked(path);
        return ResponseEntity.status(HttpStatus.CREATED).body(asset);
    }
}