package com.kaoyan.studio.modules.auth;

import com.kaoyan.studio.common.BizException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RegistrationPolicyTest {
    @Test
    void acceptsChineseUsernameAndDefaultsDisplayName() {
        var v = RegistrationPolicy.validate("  考研_阿林-01 ", "   ", "Study2027!", "Study2027!");
        assertEquals("考研_阿林-01", v.username());
        assertEquals("考研_阿林-01", v.displayName());
        assertEquals("Study2027!", v.password());
    }

    @Test
    void rejectsInvalidUsernamePasswordAndConfirmationWithSpecificReasons() {
        assertEquals(400, assertThrows(BizException.class,
                () -> RegistrationPolicy.validate("ab", "", "Study2027", "Study2027")).getCode());
        assertThrows(BizException.class, () -> RegistrationPolicy.validate("name@bad", "", "Study2027", "Study2027"));
        assertThrows(BizException.class, () -> RegistrationPolicy.validate("valid_name", "", "abcdefgh", "abcdefgh"));
        assertThrows(BizException.class, () -> RegistrationPolicy.validate("valid_name", "", "12345678", "12345678"));
        assertThrows(BizException.class, () -> RegistrationPolicy.validate("valid_name", "", " password1", " password1"));
        assertEquals("两次输入的密码不一致", assertThrows(BizException.class,
                () -> RegistrationPolicy.validate("valid_name", "", "Study2027", "Study2028")).getMessage());
        assertThrows(BizException.class, () -> RegistrationPolicy.validate("valid_name", "", "中文密码Study2027".repeat(5), "中文密码Study2027".repeat(5)));
    }

    @Test
    void normalizesAndBoundsDisplayName() {
        assertEquals("小林", RegistrationPolicy.normalizeDisplayName(" 小林 ", "lin_user"));
        assertEquals(400, assertThrows(BizException.class,
                () -> RegistrationPolicy.validate("lin_user", "很长".repeat(13), "Study2027", "Study2027")).getCode());
        assertThrows(BizException.class, () -> RegistrationPolicy.validate("lin_user", "第一\n第二", "Study2027", "Study2027"));
    }
}
