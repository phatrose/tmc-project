package vn.tmc.central.systemadmin.internal.service;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Mục 8: backup logic thật của toàn bộ bảng public sang file JSON nén gzip
 * trong thư mục backup (volume riêng), kèm SHA-256 và số dòng từng bảng.
 * Không nhận đường dẫn từ client; tên file do hệ thống sinh (UUIDv4).
 * Đây là bản sao logic để khôi phục/kiểm toán, không thay thế pg_dump/WAL
 * ở tầng vận hành production (ghi rõ trong báo cáo mục 8).
 */
public final class DatabaseBackupService {

    public record BackupResult(String backupId, Path file, long sizeBytes, String sha256,
                               Map<String, Long> rowCounts, Instant createdAt) {}

    private final JdbcTemplate jdbc;
    private final Path backupDir;
    private final ObjectMapper json;
    private final Clock clock;

    public DatabaseBackupService(JdbcTemplate jdbc, Path backupDir, ObjectMapper json, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc required");
        this.backupDir = Objects.requireNonNull(backupDir, "backupDir required");
        this.json = json == null ? new ObjectMapper() : json;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public BackupResult backup() {
        String backupId = UUID.randomUUID().toString();
        Instant now = clock.instant();
        try {
            Files.createDirectories(backupDir);
            vn.tmc.contracts.KeystoreFile.tightenDir(backupDir);
            List<String> tables = jdbc.queryForList(
                    "SELECT table_name FROM information_schema.tables "
                            + "WHERE table_schema = 'public' AND table_type = 'BASE TABLE' ORDER BY table_name",
                    String.class);
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("backupId", backupId);
            root.put("createdAt", now.toString());
            root.put("format", "tmc-logical-json-v1");
            Map<String, Object> tablesNode = new LinkedHashMap<>();
            Map<String, Long> rowCounts = new LinkedHashMap<>();
            for (String table : tables) {
                if (!table.matches("[a-z0-9_]+")) continue;
                List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM \"" + table + "\"");
                List<Map<String, Object>> safeRows = new ArrayList<>(rows.size());
                for (Map<String, Object> row : rows) {
                    Map<String, Object> safe = new LinkedHashMap<>();
                    row.forEach((k, v) -> safe.put(k, stringify(v)));
                    safeRows.add(safe);
                }
                tablesNode.put(table, safeRows);
                rowCounts.put(table, (long) rows.size());
            }
            root.put("tables", tablesNode);
            root.put("rowCounts", rowCounts);
            Path file = backupDir.resolve("tmc-backup-" + backupId + ".json.gz");
            Path tmp = backupDir.resolve(file.getFileName() + ".tmp." + UUID.randomUUID());
            try (OutputStream out = new GZIPOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                json.writeValue(out, root);
            }
            vn.tmc.contracts.KeystoreFile.tighten(tmp);
            Files.move(tmp, file);
            vn.tmc.contracts.KeystoreFile.tighten(file);
            byte[] bytes = Files.readAllBytes(file);
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            return new BackupResult(backupId, file, bytes.length, sha, rowCounts, now);
        } catch (IOException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("Backup thất bại.", e);
        }
    }

    private static Object stringify(Object v) {
        if (v == null || v instanceof Number || v instanceof Boolean) return v;
        if (v instanceof byte[] bytes) return java.util.Base64.getEncoder().encodeToString(bytes);
        return String.valueOf(v);
    }
}
