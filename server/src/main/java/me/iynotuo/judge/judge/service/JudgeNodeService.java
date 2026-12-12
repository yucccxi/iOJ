package me.iynotuo.judge.judge.service;

import me.iynotuo.judge.common.exception.BusinessException;
import me.iynotuo.judge.common.exception.ErrorCode;
import me.iynotuo.judge.judge.entity.JudgeNode;
import me.iynotuo.judge.judge.mapper.JudgeNodeMapper;
import me.iynotuo.judge.protocol.JudgeHello;
import me.iynotuo.judge.protocol.Language;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Maintains the judge node registry. Liveness itself lives in the WebSocket session registry;
 * this service only mirrors connection transitions and capabilities into the database.
 */
@Service
public class JudgeNodeService {

    private static final Logger log = LoggerFactory.getLogger(JudgeNodeService.class);

    private final JudgeNodeMapper judgeNodeMapper;

    public JudgeNodeService(JudgeNodeMapper judgeNodeMapper) {
        this.judgeNodeMapper = judgeNodeMapper;
    }

    /**
     * Registers or refreshes a node after a successful hello.
     */
    @Transactional
    public void connect(JudgeHello hello, Long keyId) {
        if (hello == null || hello.nodeId() == null || hello.nodeId().isBlank()) {
            throw BusinessException.of(ErrorCode.BAD_REQUEST, "nodeId 不能为空");
        }
        String nodeId = hello.nodeId().trim();
        JudgeNode existing = judgeNodeMapper.findById(nodeId);
        if (existing != null && !Objects.equals(existing.getKeyId(), keyId)) {
            throw BusinessException.of(ErrorCode.CONFLICT, "该 nodeId 已被其他 key 注册");
        }
        JudgeNode keyOwner = judgeNodeMapper.findByKeyId(keyId);
        if (keyOwner != null && !Objects.equals(keyOwner.getId(), nodeId)) {
            throw BusinessException.of(ErrorCode.CONFLICT, "一个判题 key 只能绑定一个 nodeId");
        }
        LocalDateTime now = LocalDateTime.now();
        JudgeNode node = existing == null ? new JudgeNode() : existing;
        node.setId(nodeId);
        node.setKeyId(keyId);
        node.setHostname(hello.hostname());
        node.setVersion(hello.version());
        node.setLanguages(joinLanguages(hello.languages()));
        node.setMaxConcurrency(Math.max(1, hello.maxConcurrency()));
        node.setRunningTasks(0);
        node.setIsolateVersion(hello.isolateVersion());
        node.setStatus("ONLINE");
        node.setLastHeartbeatAt(now);
        node.setUpdatedAt(now);
        if (existing == null) {
            node.setCreatedAt(now);
            judgeNodeMapper.insert(node);
        } else {
            judgeNodeMapper.updateHeartbeat(node);
        }
    }

    /**
     * Marks a node offline when its WebSocket connection closes.
     */
    @Transactional
    public void disconnect(String nodeId) {
        JudgeNode node = judgeNodeMapper.findById(nodeId);
        if (node == null) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        node.setStatus("OFFLINE");
        node.setRunningTasks(0);
        node.setLastHeartbeatAt(now);
        node.setUpdatedAt(now);
        judgeNodeMapper.updateHeartbeat(node);
        log.info("判题节点离线 nodeId={}", nodeId);
    }

    /**
     * Marks every node offline at server startup; no WebSocket connection survives a restart.
     */
    @Transactional
    public void markAllOffline() {
        judgeNodeMapper.markAllOffline(LocalDateTime.now());
    }

    public List<JudgeNode> list() {
        return judgeNodeMapper.findAll();
    }

    private String joinLanguages(List<Language> languages) {
        if (languages == null || languages.isEmpty()) {
            return null;
        }
        return String.join(",", languages.stream().map(Enum::name).toList());
    }

    /**
     * Parses the comma-separated capability string used by the database column.
     */
    public static List<Language> parseLanguages(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(part -> !part.isEmpty())
                .map(Language::valueOf)
                .toList();
    }
}
