package com.scoresync.web.dto;

/**
 * 视频库列表排序方向
 */
public enum VideoSortDirection {
    ASC("asc"),
    DESC("desc");

    private final String requestValue;

    VideoSortDirection(String requestValue) {
        this.requestValue = requestValue;
    }

    public String requestValue() {
        return requestValue;
    }

    /**
     * 按请求值解析排序方向，大小写不敏感
     */
    public static VideoSortDirection fromRequest(String value) {
        for (VideoSortDirection direction : values()) {
            if (direction.requestValue.equalsIgnoreCase(value)) {
                return direction;
            }
        }
        return null;
    }
}
