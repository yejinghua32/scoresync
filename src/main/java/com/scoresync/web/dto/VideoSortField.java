package com.scoresync.web.dto;

/**
 * 视频库列表排序字段
 */
public enum VideoSortField {
    FILE_NAME("fileName"),
    SOURCE("source"),
    MODIFIED_AT("modifiedAt");

    private final String requestValue;

    VideoSortField(String requestValue) {
        this.requestValue = requestValue;
    }

    public String requestValue() {
        return requestValue;
    }

    /**
     * 按请求值解析排序字段，大小写不敏感
     */
    public static VideoSortField fromRequest(String value) {
        for (VideoSortField field : values()) {
            if (field.requestValue.equalsIgnoreCase(value)) {
                return field;
            }
        }
        return null;
    }
}
