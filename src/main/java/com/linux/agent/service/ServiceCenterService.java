package com.linux.agent.service;

import com.linux.agent.audit.AuditService;
import com.linux.agent.domain.ChangeRecord;
import com.linux.agent.domain.ConfigVersion;
import com.linux.agent.domain.ServiceEntry;
import com.linux.agent.repository.ServiceCenterRepository;
import com.linux.agent.security.AuthInterceptor;
import com.linux.agent.security.Tokens;
import com.linux.agent.web.AppException;
import com.linux.agent.web.ErrorCode;
import com.linux.agent.web.TextDiff;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ServiceCenterService {

    private final ServiceCenterRepository repository;
    private final Tokens tokens;
    private final AuditService audit;

    public ServiceCenterService(ServiceCenterRepository repository, Tokens tokens, AuditService audit) {
        this.repository = repository;
        this.tokens = tokens;
        this.audit = audit;
    }

    public List<ServiceEntry> list() {
        return List.copyOf(repository.load().services);
    }

    public List<Map<String, Object>> listMaps() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (ServiceEntry entry : repository.load().services) {
            result.add(toMap(entry));
        }
        return result;
    }

    public synchronized Map<String, Object> upsert(Map<String, Object> body) {
        String id = str(body.get("id"));
        ServiceCenterRepository.ServiceCenterDocument doc = repository.load();
        ServiceEntry entry;
        if (id != null) {
            entry = findService(doc, id);
        } else {
            String name = str(body.get("name"));
            if (name == null || name.isBlank()) {
                throw AppException.validation("name is required");
            }
            entry = new ServiceEntry();
            entry.id = "svc-" + tokens.shortId();
            entry.name = name;
            entry.createdAt = Instant.now();
            doc.services.add(entry);
        }
        assign(entry, body);
        entry.updatedAt = Instant.now();
        repository.save(doc);
        recordChange(doc, entry.id, id == null ? "service_create" : "service_update",
                Map.of("name", String.valueOf(entry.name)));
        audit.append("service", operator(), id == null ? "create" : "update", "service:" + entry.id,
                "success", Map.of());
        return toMap(entry);
    }

    public Map<String, Object> detail(String id) {
        return toMap(findService(repository.load(), requireId(id)));
    }

    public synchronized Map<String, Object> lifecycle(Map<String, Object> body) {
        String serviceId = requireId(str(body.get("service_id")));
        String action = str(body.getOrDefault("action", ""));
        List<String> command = switch (action) {
            case "start" -> List.of("systemctl", "start");
            case "stop" -> List.of("systemctl", "stop");
            case "restart" -> List.of("systemctl", "restart");
            case "enable" -> List.of("systemctl", "enable");
            case "disable" -> List.of("systemctl", "disable");
            default -> throw AppException.validation(
                    "action must be start, stop, restart, enable or disable");
        };
        ServiceEntry service = findService(repository.load(), serviceId);
        if (service.unit == null || service.unit.isBlank()) {
            throw AppException.validation("service has no systemd unit configured");
        }
        List<String> fullCommand = new ArrayList<>(command);
        fullCommand.add(service.unit);

        boolean executed = false;
        String output;
        if (systemctlAvailable()) {
            output = exec(fullCommand);
            executed = true;
        } else {
            output = "simulated: systemctl not available";
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", action);
        detail.put("unit", service.unit);
        detail.put("executed", executed);
        detail.put("command", String.join(" ", fullCommand));
        detail.put("output", truncate(output));
        ServiceCenterRepository.ServiceCenterDocument doc = repository.load();
        recordChange(doc, serviceId, "lifecycle", detail);
        audit.append("service", operator(), "lifecycle:" + action, "service:" + serviceId,
                executed ? "success" : "simulated", Map.of());
        return Map.of("status", "ok", "action", action, "unit", service.unit,
                "executed", executed, "output", truncate(output));
    }

    public Map<String, Object> readConfig(String serviceId) {
        Path path = configPathOf(requireId(serviceId));
        return Map.of("path", path.toString(), "content", readFile(path));
    }

    public List<Map<String, Object>> versions(String serviceId) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (ConfigVersion version : repository.load().configVersions) {
            if (version.serviceId().equals(serviceId)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", version.id());
                item.put("service_id", version.serviceId());
                item.put("config_path", version.configPath());
                item.put("comment", version.comment());
                item.put("created_by", version.createdBy());
                item.put("created_at", String.valueOf(version.createdAt()));
                item.put("size_bytes",
                        version.content() == null ? 0 : version.content().getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
                result.add(item);
            }
        }
        return result;
    }

    public synchronized ConfigVersion saveVersion(Map<String, Object> body) {
        String serviceId = requireId(str(body.get("service_id")));
        ServiceEntry service = findService(repository.load(), serviceId);
        Object rawContent = body.get("content");
        if (rawContent == null) {
            throw AppException.validation("content is required");
        }
        ConfigVersion version = new ConfigVersion(
                "cv-" + tokens.shortId(),
                serviceId,
                service.configPath,
                String.valueOf(rawContent),
                str(body.get("comment")),
                operator(),
                Instant.now());
        ServiceCenterRepository.ServiceCenterDocument doc = repository.load();
        doc.configVersions.add(version);
        recordChange(doc, serviceId, "config_save",
                Map.of("version_id", version.id(), "comment", String.valueOf(version.comment())));
        repository.save(doc);
        audit.append("service", operator(), "config-save", "service:" + serviceId, "success",
                Map.of("version_id", version.id()));
        return version;
    }

    public ConfigVersion versionDetail(String id) {
        if (id == null || id.isBlank()) {
            throw AppException.validation("id is required");
        }
        return repository.load().configVersions.stream()
                .filter(v -> v.id().equals(id))
                .findFirst()
                .orElseThrow(() -> AppException.notFound("version_not_found"));
    }

    public Map<String, Object> previewConfig(String serviceId, String versionId) {
        ServiceEntry service = findService(repository.load(), requireId(serviceId));
        ConfigVersion target = configVersionOf(service, requireId(versionId));
        Path path = existingConfigPath(service);
        String current = readFile(path);
        Map<String, Object> result = new LinkedHashMap<>(configDiff(current, nullToEmpty(target.content())));
        result.put("path", path.toString());
        result.put("base_revision", configRevision(path, target.id(), current));
        return result;
    }

    public synchronized Map<String, Object> publishConfig(Map<String, Object> body) {
        return applyPreviewedConfig(body, "config_publish", "config-publish");
    }

    public Map<String, Object> diff(String fromId, String toId) {
        if (fromId == null || toId == null) {
            throw AppException.validation("from and to are required");
        }
        String fromContent;
        String toContent;
        if ("disk".equals(toId)) {
            ConfigVersion from = versionDetail(fromId);
            fromContent = nullToEmpty(from.content());
            toContent = readFile(guardConfigPath(from.configPath()));
        } else {
            fromContent = nullToEmpty(versionDetail(fromId).content());
            toContent = nullToEmpty(versionDetail(toId).content());
        }
        return configDiff(fromContent, toContent);
    }

    private Map<String, Object> configDiff(String fromContent, String toContent) {
        List<Map<String, Object>> lines;
        try {
            lines = TextDiff.diffLines(fromContent.split("\n", -1), toContent.split("\n", -1));
        } catch (IllegalArgumentException e) {
            throw AppException.validation("配置内容过大，无法生成差异预览");
        }
        long added = lines.stream().filter(l -> "add".equals(l.get("op"))).count();
        long removed = lines.stream().filter(l -> "remove".equals(l.get("op"))).count();
        return Map.of("lines", lines, "added", added, "removed", removed);
    }

    public Map<String, Object> drift(String serviceId, String versionId) {
        ServiceCenterRepository.ServiceCenterDocument doc = repository.load();
        ServiceEntry service = findService(doc, requireId(serviceId));
        if (service.configPath == null || service.configPath.isBlank()) {
            throw AppException.validation("service has no config_path configured");
        }
        List<ConfigVersion> versions = doc.configVersions.stream()
                .filter(v -> v.serviceId().equals(service.id))
                .toList();
        if (versions.isEmpty()) {
            throw AppException.notFound("no saved versions for this service");
        }
        ConfigVersion baseline;
        if (versionId != null && !versionId.isBlank()) {
            baseline = versions.stream()
                    .filter(v -> v.id().equals(versionId))
                    .findFirst()
                    .orElseThrow(() -> AppException.notFound("version_not_found"));
        } else {
            baseline = defaultBaseline(doc, service, versions);
        }
        String disk = readFile(guardConfigPath(service.configPath));
        boolean drifted = !nullToEmpty(baseline.content()).equals(nullToEmpty(disk));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("service_id", serviceId);
        result.put("baseline_version_id", baseline.id());
        result.put("drifted", drifted);
        if (drifted) {
            List<Map<String, Object>> lines =
                    TextDiff.diffLines(nullToEmpty(baseline.content()).split("\n", -1), disk.split("\n", -1));
            result.put("diff", lines);
        }
        return result;
    }

    private ConfigVersion defaultBaseline(ServiceCenterRepository.ServiceCenterDocument doc, ServiceEntry service,
                                          List<ConfigVersion> versions) {
        ConfigVersion latestDraft = null;
        // 发布或回滚后，以实际应用的版本检测漂移。旧记录没有应用历史时沿用草稿基准。
        for (int i = doc.changes.size() - 1; i >= 0; i--) {
            ChangeRecord change = doc.changes.get(i);
            if (!service.id.equals(change.serviceId()) || change.detail() == null) {
                continue;
            }
            boolean applied = "config_publish".equals(change.type()) || "config_rollback".equals(change.type());
            if (!applied && (latestDraft != null || !"config_save".equals(change.type()))) {
                continue;
            }
            Object versionId = change.detail().get("version_id");
            ConfigVersion version = versions.stream().filter(v -> v.id().equals(versionId)).findFirst().orElse(null);
            if (version == null) {
                continue;
            }
            if (applied) {
                Object appliedPath = change.detail().getOrDefault("config_path", version.configPath());
                if (service.configPath.equals(appliedPath)) {
                    return version;
                }
            } else {
                latestDraft = version;
            }
        }
        return latestDraft == null ? versions.get(versions.size() - 1) : latestDraft;
    }

    public synchronized Map<String, Object> rollback(Map<String, Object> body) {
        if (body.containsKey("base_revision")) {
            Map<String, Object> result = new LinkedHashMap<>(
                    applyPreviewedConfig(body, "config_rollback", "config-rollback"));
            result.put("rolled_back_to", result.get("version_id"));
            return result;
        }
        String serviceId = requireId(str(body.get("service_id")));
        String versionId = requireId(str(body.get("version_id")));
        ServiceEntry service = findService(repository.load(), serviceId);
        ConfigVersion target = configVersionOf(service, versionId);
        if (service.configPath == null || service.configPath.isBlank()) {
            throw AppException.validation("service has no config_path configured");
        }
        writeFile(guardConfigPath(service.configPath), nullToEmpty(target.content()));
        ServiceCenterRepository.ServiceCenterDocument doc = repository.load();
        recordChange(doc, service.id, "config_rollback",
                Map.of("version_id", versionId, "config_path", service.configPath));
        audit.append("service", operator(), "config-rollback", "service:" + serviceId, "success",
                Map.of("version_id", versionId));
        return Map.of("status", "ok", "rolled_back_to", versionId);
    }

    private Map<String, Object> applyPreviewedConfig(Map<String, Object> body, String changeType, String auditAction) {
        String baseRevision = str(body.get("base_revision"));
        if (baseRevision == null || baseRevision.isBlank()) {
            throw AppException.validation("请先预览配置差异");
        }
        ServiceCenterRepository.ServiceCenterDocument doc = repository.load();
        ServiceEntry service = findService(doc, requireId(str(body.get("service_id"))));
        ConfigVersion target = configVersionOf(service, requireId(str(body.get("version_id"))));
        Path path = existingConfigPath(service);
        String current = readFile(path);
        if (!baseRevision.equals(configRevision(path, target.id(), current))) {
            throw new AppException(ErrorCode.CONFIG_CHANGED, "配置文件已变化，请重新预览");
        }
        String content = nullToEmpty(target.content());

        ConfigVersion previous = doc.configVersions.stream()
                .filter(version -> service.id.equals(version.serviceId())
                        && service.configPath.equals(version.configPath())
                        && current.equals(nullToEmpty(version.content())))
                .findFirst().orElse(null);
        if (previous == null) {
            previous = new ConfigVersion("cv-" + tokens.shortId(), service.id, service.configPath,
                    current, "变更前备份", operator(), Instant.now());
            // 先持久化原内容，进程在替换配置后退出时仍可手动恢复。
            doc.configVersions.add(previous);
            repository.save(doc);
        }
        Map<String, Object> change = Map.of("version_id", target.id(), "previous_version_id", previous.id(),
                "config_path", service.configPath, "result", "success");
        boolean changed = !current.equals(content);
        if (changed) {
            replaceConfigFile(path, current, content);
        }
        try {
            recordChange(doc, service.id, changeType, change);
        } catch (UncheckedIOException e) {
            if (changed) {
                try {
                    replaceConfigFile(path, content, current);
                } catch (AppException restoreFailure) {
                    e.addSuppressed(restoreFailure);
                }
            }
            throw e;
        }
        audit.append("service", operator(), auditAction, "service:" + service.id, "success", change);
        return Map.of("status", "ok", "version_id", target.id(), "previous_version_id", previous.id());
    }

    private ConfigVersion configVersionOf(ServiceEntry service, String versionId) {
        ConfigVersion target = versionDetail(versionId);
        if (!target.serviceId().equals(service.id)) {
            throw AppException.validation("version does not belong to this service");
        }
        return target;
    }

    private static Path existingConfigPath(ServiceEntry service) {
        if (service.configPath == null || service.configPath.isBlank()) {
            throw AppException.validation("请先登记配置文件路径");
        }
        try {
            Path path = guardConfigPath(service.configPath).toRealPath();
            FileService.ensureNotDenied(path);
            if (!Files.isRegularFile(path)) {
                throw AppException.validation("配置路径必须指向文件");
            }
            return path;
        } catch (IOException e) {
            throw AppException.notFound("无法访问服务配置文件");
        }
    }

    private static String configRevision(Path path, String versionId, String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String input = path + "\0" + versionId + "\0" + content;
            return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void replaceConfigFile(Path path, String expected, String content) {
        try {
            Path temp = Files.createTempFile(path.getParent(), ".ops-config-", ".tmp");
            try {
                Files.copy(path, temp, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                Files.writeString(temp, content, StandardCharsets.UTF_8);
                if (!expected.equals(Files.readString(path, StandardCharsets.UTF_8))) {
                    throw new AppException(ErrorCode.CONFIG_CHANGED, "配置文件已变化，请重新预览");
                }
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            throw AppException.validation("写入配置文件失败");
        }
    }

    public List<ChangeRecord> changes(String serviceId, int limit) {
        List<ChangeRecord> changes = repository.load().changes;
        List<ChangeRecord> filtered = serviceId == null
                ? changes
                : changes.stream().filter(c -> serviceId.equals(c.serviceId())).toList();
        int from = Math.max(0, filtered.size() - limit);
        List<ChangeRecord> result = new ArrayList<>();
        for (int i = filtered.size() - 1; i >= from; i--) {
            result.add(filtered.get(i));
        }
        return result;
    }

    private void recordChange(ServiceCenterRepository.ServiceCenterDocument doc,
                              String serviceId, String type, Map<String, Object> detail) {
        ChangeRecord change = new ChangeRecord("chg-" + tokens.shortId(), serviceId,
                Instant.now(), type, detail, operator());
        doc.changes.add(change);
        repository.save(doc);
    }

    private static boolean systemctlAvailable() {
        try {
            Process process = new ProcessBuilder("systemctl", "--version")
                    .redirectErrorStream(true)
                    .start();
            boolean finished = process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
            process.destroyForcibly();
            return finished && process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static String exec(List<String> command) {
        com.linux.agent.util.ProcessExec.Result result =
                com.linux.agent.util.ProcessExec.run(new ProcessBuilder(command), 15, java.util.concurrent.TimeUnit.SECONDS);
        if (result.timedOut()) {
            return "timeout";
        }
        if (result.failure() != null) {
            return "exec failed: " + result.failure().getMessage();
        }
        return result.mergedOutput();
    }

    private Path configPathOf(String serviceId) {
        ServiceEntry service = findService(repository.load(), serviceId);
        if (service.configPath == null || service.configPath.isBlank()) {
            throw AppException.validation("service has no config_path configured");
        }
        return guardConfigPath(service.configPath);
    }

    private static Path guardConfigPath(String raw) {
        Path path = Path.of(raw).normalize().toAbsolutePath();
        FileService.ensureNotDenied(path);
        return path;
    }

    private String readFile(Path path) {
        if (!Files.exists(path)) {
            throw AppException.notFound("config file not found: " + path);
        }
        try {
            return Files.readString(path, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw AppException.validation("failed to read config file");
        }
    }

    private void writeFile(Path path, String content) {
        try {
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            Files.writeString(path, content);
        } catch (IOException e) {
            throw AppException.validation("failed to write config file");
        }
    }

    private ServiceEntry findService(ServiceCenterRepository.ServiceCenterDocument doc, String idOrName) {
        return doc.services.stream()
                .filter(s -> s.id.equals(idOrName) || s.name.equals(idOrName))
                .findFirst()
                .orElseThrow(() -> AppException.notFound("service_not_found"));
    }

    private static void assign(ServiceEntry entry, Map<String, Object> body) {
        if (body.containsKey("name") && str(body.get("name")) != null) {
            entry.name = str(body.get("name"));
        }
        if (body.containsKey("asset_id")) {
            entry.assetId = str(body.get("asset_id"));
        }
        if (body.containsKey("unit")) {
            entry.unit = str(body.get("unit"));
        }
        if (body.containsKey("config_path")) {
            entry.configPath = str(body.get("config_path"));
        }
        if (body.containsKey("description")) {
            entry.description = str(body.get("description"));
        }
        if (body.containsKey("desired_state")) {
            entry.desiredState = str(body.get("desired_state"));
        }
    }

    private static Map<String, Object> toMap(ServiceEntry entry) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", entry.id);
        map.put("name", entry.name);
        map.put("asset_id", entry.assetId);
        map.put("unit", entry.unit);
        map.put("config_path", entry.configPath);
        map.put("description", entry.description);
        map.put("desired_state", entry.desiredState);
        map.put("created_at", entry.createdAt == null ? null : entry.createdAt.toString());
        map.put("updated_at", entry.updatedAt == null ? null : entry.updatedAt.toString());
        return map;
    }

    private static String requireId(String id) {
        if (id == null || id.isBlank()) {
            throw AppException.validation("id is required");
        }
        return id;
    }

    private static String truncate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() > 2000 ? value.substring(0, 2000) : value;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private String operator() {
        var attributes = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attributes instanceof org.springframework.web.context.request.ServletRequestAttributes servlet) {
            Object operator = servlet.getRequest().getAttribute(AuthInterceptor.OPERATOR_ATTRIBUTE);
            if (operator != null) {
                return operator.toString();
            }
        }
        return "system";
    }
}
