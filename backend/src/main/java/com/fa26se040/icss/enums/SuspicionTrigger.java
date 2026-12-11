package com.fa26se040.icss.enums;

/** V180: dấu hiệu AI dùng để nghi ngờ có người nấp (rule-based). */
public enum SuspicionTrigger {
    /** Người đứng khuất sau người có quyền. */
    OCCLUSION,
    /** Người xuất hiện đột ngột giữa vùng giám sát đang có người. */
    SUDDEN_APPEARANCE
}
