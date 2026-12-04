-- V163: Chuẩn hoá mã định danh viết liền (bỏ dấu gạch nối '-' và đổi SEC-00x -> SO00x)
DO $$
DECLARE
    mapping RECORD;
BEGIN
    FOR mapping IN
        SELECT * FROM (VALUES
            ('AD-001',  'AD001'),
            ('FM-001',  'FM001'),
            ('SEC-001', 'SO001'),
            ('SEC-002', 'SO002'),
            ('SEC-003', 'SO003'),
            ('SEC-004', 'SO004'),
            ('SV-001',  'SV001')
        ) AS t(old_code, new_code)
    LOOP
        UPDATE users u
        SET user_code = mapping.new_code,
            updated_at = CURRENT_TIMESTAMP
        WHERE u.user_code = mapping.old_code
          AND NOT EXISTS (
              SELECT 1 FROM users u2
              WHERE u2.deleted_at IS NULL
                AND UPPER(u2.user_code) = UPPER(mapping.new_code)
          );

        UPDATE face_data fd
        SET code = mapping.new_code,
            image_front_url = CASE
                WHEN fd.image_front_url LIKE '%/' || mapping.old_code || '/' || mapping.old_code || '_%'
                    THEN REPLACE(
                        fd.image_front_url,
                        '/' || mapping.old_code || '/' || mapping.old_code || '_',
                        '/' || mapping.new_code || '/' || mapping.new_code || '_'
                    )
                ELSE fd.image_front_url
            END
        WHERE fd.code = mapping.old_code;

        UPDATE camera_access_logs
        SET user_code = mapping.new_code
        WHERE user_code = mapping.old_code;

        UPDATE security_incidents
        SET subject_user_code = mapping.new_code
        WHERE subject_user_code = mapping.old_code;
    END LOOP;
END $$;
