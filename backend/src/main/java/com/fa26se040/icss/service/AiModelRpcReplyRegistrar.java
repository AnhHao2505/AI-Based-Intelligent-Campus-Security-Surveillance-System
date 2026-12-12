package com.fa26se040.icss.service;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * G4 P2+P3: đăng ký AiModelService nhận reply RPC bất đồng bộ (CONVERT_MODEL / VALIDATE_MODEL) từ EdgeMqttControlService.
 * Tách lớp riêng để lời gọi đi qua proxy Spring của AiModelService (@Transactional có hiệu lực).
 */
@Component
@RequiredArgsConstructor
public class AiModelRpcReplyRegistrar {

    private final EdgeMqttControlService edgeMqttControlService;
    private final AiModelService aiModelService;

    @PostConstruct
    void register() {
        edgeMqttControlService.addRpcReplyListener(aiModelService::handleRpcReply);
    }
}
