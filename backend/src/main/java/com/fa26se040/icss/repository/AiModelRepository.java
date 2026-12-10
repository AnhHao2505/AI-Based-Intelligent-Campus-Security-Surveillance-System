package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.AiModel;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AiModelRepository extends JpaRepository<AiModel, UUID> {

    List<AiModel> findAllByOrderByCreatedAtDesc();

    /** V178 (BR-AIM-02): model còn dùng (khác RETIRED) cùng sha256. */
    Optional<AiModel> findFirstBySha256AndStatusNot(String sha256, String status);

    Optional<AiModel> findByRpcCorrelationId(String rpcCorrelationId);

    /** Bản .onnx còn dùng chuyển từ model .pt này. */
    Optional<AiModel> findFirstBySourceModelIdAndStatusNot(UUID sourceModelId, String status);

    /** Lệnh RPC quá hạn: đang CONVERTING / VALIDATING, gửi trước mốc cutoff. */
    List<AiModel> findByStatusInAndRpcCorrelationIdIsNotNullAndRpcSentAtBefore(Collection<String> statuses,
                                                                               OffsetDateTime cutoff);

    /**
     * Giành quyền xử lý kết quả của một lệnh RPC (reply MQTT, API nội bộ, job quá hạn, xoá): xoá rpc_correlation_id có
     * điều kiện. 1 dòng = người duy nhất được ghi kết quả; 0 dòng = đã có bên khác xử lý (hoặc reply cũ) -> bỏ qua.
     * Cùng cách MF3 (UPDATE có điều kiện, không @Version / SELECT FOR UPDATE).
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE ai_models SET rpc_correlation_id = NULL, updated_at = now() "
            + "WHERE id = :id AND rpc_correlation_id = :correlationId AND status = :status", nativeQuery = true)
    int claimRpcResult(@Param("id") UUID id, @Param("correlationId") String correlationId, @Param("status") String status);
}
