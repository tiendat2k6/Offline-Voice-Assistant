package com.example.trolyao

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceCommandParserTest {

    @Test
    fun matchesVietnameseCommandsWithAndWithoutTonePrecision() {
        assertEquals(VoiceCommandParser.Result.IntentMatched("time"), VoiceCommandParser.parse("KIỂM TRA ĐỒNG HỒ"))
        assertEquals(VoiceCommandParser.Result.IntentMatched("time"), VoiceCommandParser.parse("xem giờ hiện tại"))

        assertEquals(VoiceCommandParser.Result.IntentMatched("light"), VoiceCommandParser.parse("CHẾ ĐỘ CHIẾU SÁNG"))
        assertEquals(VoiceCommandParser.Result.IntentMatched("light"), VoiceCommandParser.parse("bật công tắc đèn"))
        assertEquals(VoiceCommandParser.Result.IntentMatched("light"), VoiceCommandParser.parse("đóng công tắc đèn"))

        assertEquals(VoiceCommandParser.Result.IntentMatched("lock_screen"), VoiceCommandParser.parse("chế độ ngủ đông"))
        assertEquals(VoiceCommandParser.Result.IntentMatched("lock_screen"), VoiceCommandParser.parse("đóng màn hình lại"))

        assertEquals(VoiceCommandParser.Result.IntentMatched("override"), VoiceCommandParser.parse("bật chế độ tập trung"))

        assertEquals(VoiceCommandParser.Result.IntentMatched("trigger_relax"), VoiceCommandParser.parse("bật chế độ nghỉ ngơi"))
        assertEquals(VoiceCommandParser.Result.IntentMatched("trigger_relax"), VoiceCommandParser.parse("chế độ giải lao"))

        assertEquals(VoiceCommandParser.Result.IntentMatched("lockdown"), VoiceCommandParser.parse("đóng băng hệ thống"))
        assertEquals(VoiceCommandParser.Result.IntentMatched("lockdown"), VoiceCommandParser.parse("cách ly hệ thống"))
        assertEquals(VoiceCommandParser.Result.IntentMatched("lockdown"), VoiceCommandParser.parse("phong tỏa hệ thống"))
        assertEquals(VoiceCommandParser.Result.IntentMatched("lockdown"), VoiceCommandParser.parse("kích hoạt giao thức bảo mật"))
        assertEquals(VoiceCommandParser.Result.IntentMatched("lockdown"), VoiceCommandParser.parse("kích hoạt chế độ cách ly"))
        assertEquals(VoiceCommandParser.Result.IntentMatched("lockdown"), VoiceCommandParser.parse("kích hoạt giao thức phong tỏa"))

        assertEquals(VoiceCommandParser.Result.IntentMatched("trigger_assistant"), VoiceCommandParser.parse("mở trợ lý google"))
        assertEquals(VoiceCommandParser.Result.IntentMatched("mute_notifications"), VoiceCommandParser.parse("tạm tắt thông báo"))
        assertEquals(VoiceCommandParser.Result.IntentMatched("mute_notifications"), VoiceCommandParser.parse("im lặng mười phút"))
        assertEquals(VoiceCommandParser.Result.IntentMatched("unmute_notifications"), VoiceCommandParser.parse("bật đọc thông báo"))
    }

    @Test
    fun ignoresCasualVietnameseToPreventFalseLockdownOrTriggers() {
        assertEquals(VoiceCommandParser.Result.Ignored, VoiceCommandParser.parse("phong tỏa rồi"))
        assertEquals(VoiceCommandParser.Result.Ignored, VoiceCommandParser.parse("kích hoạt phong tỏa"))
        assertEquals(VoiceCommandParser.Result.Ignored, VoiceCommandParser.parse("bật đèn lên đi"))
        assertEquals(VoiceCommandParser.Result.Ignored, VoiceCommandParser.parse("mấy giờ rồi bạn ơi"))
        assertEquals(VoiceCommandParser.Result.Ignored, VoiceCommandParser.parse("chế độ này hay đấy"))
    }
}
