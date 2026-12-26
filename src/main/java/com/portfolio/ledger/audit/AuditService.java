package com.portfolio.ledger.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ledger.user.User;
import org.springframework.stereotype.Service;

import java.util.Map;

@Service
public class AuditService {
    private final AuditLogRepository auditLogRepository;
    private final ObjectMapper objectMapper;

    public AuditService(AuditLogRepository auditLogRepository, ObjectMapper objectMapper) {
        this.auditLogRepository = auditLogRepository;
        this.objectMapper = objectMapper;
    }

    public void record(User actor, String action, String entityType, String entityId, Map<String, ?> metadata) {
        auditLogRepository.save(new AuditLog(
                actor, action, entityType, entityId, objectMapper.valueToTree(metadata)));
    }
}
