package com.scoresync.repository;

/**
 * 视频资源仓库，负责管理单个视频文件的元数据。
 * 记录文件的绝对路径、显示名称、大小、修改时间等信息。
 */

import com.scoresync.domain.VideoAsset;
import com.scoresync.domain.VideoOriginType;
import com.scoresync.support.DomainNotFoundException;
import com.scoresync.web.dto.VideoSortDirection;
import com.scoresync.web.dto.VideoSortField;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.SimpleJdbcInsert;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

@Repository
public class VideoAssetRepository {

    private final JdbcTemplate jdbc;
    private final SimpleJdbcInsert insert;
    private static final RowMapper<VideoAsset> ROW_MAPPER = (rs, rowNum) ->
            new VideoAsset(rs.getLong("id"), rs.getObject("source_id") != null ? rs.getLong("source_id") : null,
                    rs.getString("absolute_path"), rs.getString("display_name"),
                    rs.getLong("file_size"), rs.getLong("modified_at"),
                    VideoOriginType.valueOf(rs.getString("origin_type")),
                    Instant.parse(rs.getString("created_at")), Instant.parse(rs.getString("updated_at")));

    public VideoAssetRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.insert = new SimpleJdbcInsert(jdbc).withTableName("video_asset").usingGeneratedKeyColumns("id");
    }

    /**
     * 新增视频资源记录
     *
     * @param sourceId     关联的视频源ID（可为null）
     * @param absolutePath 文件绝对路径
     * @param displayName  显示名称
     * @param fileSize     文件大小
     * @param modifiedAt   文件修改时间戳
     * @param originType   视频来源类型
     * @return 新建记录的主键ID
     */
    public long insert(Long sourceId, String absolutePath, String displayName,
                       long fileSize, long modifiedAt, VideoOriginType originType) {
        Instant now = Instant.now();
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("source_id", sourceId)
                .addValue("absolute_path", absolutePath)
                .addValue("display_name", displayName)
                .addValue("file_size", fileSize)
                .addValue("modified_at", modifiedAt)
                .addValue("origin_type", originType.name())
                .addValue("created_at", now.toString())
                .addValue("updated_at", now.toString());
        return insert.executeAndReturnKey(params).longValue();
    }

    public VideoAsset findById(long id) {
        try {
            return jdbc.queryForObject("SELECT * FROM video_asset WHERE id = ?", ROW_MAPPER, id);
        } catch (EmptyResultDataAccessException e) {
            throw new DomainNotFoundException("视频资源不存在");
        }
    }

    public List<VideoAsset> findAll() {
        return jdbc.query("SELECT * FROM video_asset", ROW_MAPPER);
    }

    /**
     * 分页查询视频资产
     * 可按文件名过滤并选择白名单排序，未指定排序时按登记顺序倒序
     *
     * @param offset    起始偏移
     * @param limit     返回数量上限
     * @param search    文件名关键字，为空时不过滤
     * @param sortField 排序字段，为 null 时按 id 倒序
     * @param direction 排序方向，为 null 时按降序
     */
    public List<VideoAsset> findPage(int offset, int limit, String search,
                                     VideoSortField sortField, VideoSortDirection direction) {
        boolean hasSearch = search != null && !search.isBlank();
        String where = hasSearch ? " WHERE display_name LIKE ?" : "";
        String orderBy = orderBy(sortField, direction);
        String join = sortField == VideoSortField.SOURCE
                ? " LEFT JOIN video_source vs ON va.source_id = vs.id"
                : "";
        String selectSql = "SELECT va.* FROM video_asset va";
        if (sortField == VideoSortField.SOURCE) {
            String normalized = "REPLACE(COALESCE(vs.root_path, ''), '\\', '/')";
            String lastSeparator = "LENGTH(" + normalized + ") - LENGTH(REPLACE(" + normalized + ", '/', ''))";
            String lastSegment = "SUBSTR(" + normalized + ", " + lastSeparator + " + 1)";
            selectSql = "SELECT va.*, CASE WHEN va.source_id IS NULL THEN 0 ELSE 1 END AS source_group, "
                    + "CASE WHEN va.source_id IS NULL THEN '本地' ELSE " + lastSegment + " END AS source_name "
                    + "FROM video_asset va";
        }
        String sql = selectSql + join + where + orderBy + " LIMIT ? OFFSET ?";
        if (!hasSearch) {
            return jdbc.query(sql, ROW_MAPPER, limit, offset);
        }
        return jdbc.query(sql, ROW_MAPPER, "%" + search.trim() + "%", limit, offset);
    }

    private String orderBy(VideoSortField sortField, VideoSortDirection direction) {
        if (sortField == null) {
            return " ORDER BY va.id DESC";
        }
        String sqlDirection = direction == VideoSortDirection.ASC ? " ASC" : " DESC";
        String column = switch (sortField) {
            case FILE_NAME -> "va.display_name COLLATE NOCASE";
            case SOURCE -> "source_name COLLATE NOCASE";
            case MODIFIED_AT -> "va.modified_at";
        };
        StringBuilder sql = new StringBuilder(" ORDER BY ");
        if (sortField == VideoSortField.SOURCE) {
            sql.append("source_group DESC, ");
        }
        sql.append(column).append(sqlDirection).append(", va.id DESC");
        return sql.toString();
    }

    /**
     * 统计视频资产数量
     *
     * @param search 文件名关键字，为空时统计全部
     */
    public int count(String search) {
        Integer count;
        if (search == null || search.isBlank()) {
            count = jdbc.queryForObject("SELECT COUNT(*) FROM video_asset", Integer.class);
        } else {
            count = jdbc.queryForObject("SELECT COUNT(*) FROM video_asset WHERE display_name LIKE ?",
                    Integer.class, "%" + search.trim() + "%");
        }
        return count == null ? 0 : count;
    }

    public int update(VideoAsset asset) {
        return jdbc.update("""
                        UPDATE video_asset SET source_id = ?, absolute_path = ?, display_name = ?,
                        file_size = ?, modified_at = ?, origin_type = ?, updated_at = ? WHERE id = ?""",
                asset.sourceId(), asset.absolutePath(), asset.displayName(),
                asset.fileSize(), asset.modifiedAt(), asset.originType().name(),
                Instant.now().toString(), asset.id());
    }

    public int delete(long id) {
        return jdbc.update("DELETE FROM video_asset WHERE id = ?", id);
    }
}
