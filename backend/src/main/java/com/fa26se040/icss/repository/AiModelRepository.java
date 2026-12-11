package com.fa26se040.icss.repository;

import com.fa26se040.icss.entity.AiModel;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AiModelRepository extends JpaRepository<AiModel, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM AiModel m WHERE m.id = :id")
    Optional<AiModel> findByIdForUpdate(@Param("id") UUID id);

    List<AiModel> findAllByOrderByCreatedAtDesc();

    /** V182 (BR-AIM-02): model còn dùng (khác RETIRED) cùng sha256. */
    Optional<AiModel> findFirstBySha256AndStatusNot(String sha256, String status);

    Optional<AiModel> findByRpcCorrelationId(String rpcCorrelationId);

    /** Bản .onnx còn dùng chuyển từ model .pt này. */
    Optional<AiModel> findFirstBySourceModelIdAndStatusNot(UUID sourceModelId, String status);

    /** Lệnh RPC quá hạn (CONVERTING / VALIDATING, hoặc kiểm lại model version ACTIVE đang dùng), gửi trước mốc cutoff. */
    List<AiModel> findByRpcCorrelationIdIsNotNullAndRpcSentAtBefore(OffsetDateTime cutoff);

    /**
     * Giành quyền xử lý kết quả của một lệnh RPC (reply MQTT, API nội bộ, job quá hạn, xoá): xoá rpc_correlation_id có
     * điều kiện. 1 dòng = người duy nhất được ghi kết quả; 0 dòng = đã có bên khác xử lý (hoặc reply cũ) -> bỏ qua.
     * Cùng cách MF3 (UPDATE có điều kiện, không @Version / SELECT FOR UPDATE).
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE ai_models SET rpc_correlation_id = NULL, updated_at = now() "
            + "WHERE id = :id AND rpc_correlation_id = :correlationId AND status = :status", nativeQuery = true)
    int claimRpcResult(@Param("id") UUID id, @Param("correlationId") String correlationId, @Param("status") String status);

    /**
     * Xoá model (BR-AIM-06), bước 1: chuyển RETIRED có điều kiện (không BUILT_IN, chưa RETIRED) và giữ khoá dòng tới hết
     * transaction. Bước 2 (service) đếm version trỏ tới model bằng câu lệnh mới, thấy cả version vừa commit; còn version thì
     * ném 409 để rollback. Cặp với {@link #lockUsableForVersion}: hai luồng cùng UPDATE dòng ai_models nên chạy tuần tự.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE ai_models SET status = 'RETIRED', rpc_correlation_id = NULL, rpc_edge_id = NULL, "
            + "rpc_sent_at = NULL, updated_at = now() "
            + "WHERE id = :id AND status NOT IN ('BUILT_IN', 'RETIRED')", nativeQuery = true)
    int retireIfDeletable(@Param("id") UUID id);

    /**
     * Tạo version trỏ tới model: khoá dòng model bằng UPDATE có điều kiện (còn VALIDATED / BUILT_IN) tới hết transaction.
     * 0 dòng = model đã bị xoá / đổi trạng thái (kể cả khi luồng xoá vừa commit trước) -> không tạo version.
     * Không clear persistence context: createVersion còn giữ version ACTIVE đã nạp.
     */
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE ai_models SET updated_at = now() "
            + "WHERE id = :id AND status IN ('VALIDATED', 'BUILT_IN')", nativeQuery = true)
    int lockUsableForVersion(@Param("id") UUID id);

    /**
     * Khôi phục (rollback) version cũ: khoá dòng model của version đích bằng UPDATE có điều kiện, chặn model REJECTED /
     * RETIRED. 0 dòng = không khôi phục được. Kết quả kiểm tra của edge tới cùng lúc (claimRpcResult) chờ khoá này.
     */
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE ai_models SET updated_at = now() "
            + "WHERE id = :id AND status NOT IN ('REJECTED', 'RETIRED')", nativeQuery = true)
    int lockForRollback(@Param("id") UUID id);

    /** Trạng thái đọc thẳng DB (không qua persistence context), dùng cho câu lỗi sau khi khoá thất bại. */
    @Query(value = "SELECT status FROM ai_models WHERE id = :id", nativeQuery = true)
    Optional<String> findStatusById(@Param("id") UUID id);
}
