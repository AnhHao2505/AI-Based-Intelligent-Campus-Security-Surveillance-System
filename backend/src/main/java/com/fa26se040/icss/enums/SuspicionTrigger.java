package com.fa26se040.icss.enums;

/** Dấu hiệu AI dùng để nghi ngờ có người cố tình bám đuôi / trà trộn sau người có quyền. */
public enum SuspicionTrigger {
    /** Đi bám sát sau người hoặc nhóm người có quyền đang di chuyển trong vùng giám sát. */
    TRAILING,
    /** Lách nấp kín sau lưng người có quyền đang di chuyển làm mất khung hình riêng. */
    SWALLOWED,
    /** Tách ra trực tiếp từ sau người hoặc nhóm người có quyền đang di chuyển. */
    PEEL_OFF,
    /** @deprecated Nhãn cũ (V180): giữ để đọc dữ liệu lịch sử trước V193. */
    @Deprecated
    OCCLUSION,
    /** @deprecated Nhãn cũ (V180): giữ để đọc dữ liệu lịch sử trước V193. */
    @Deprecated
    SUDDEN_APPEARANCE
}
