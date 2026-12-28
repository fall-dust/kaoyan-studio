package com.kaoyan.studio.modules.bank;

import com.kaoyan.studio.common.BizException;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SubjectCodesTest {

    @Test
    void legacyAliasesNormalizeToV35StandardCodes() {
        assertEquals("204", SubjectCodes.normalizeForWrite("English"));
        assertEquals("204", SubjectCodes.normalizeForWrite("eng"));
        assertEquals("302", SubjectCodes.normalizeForWrite("math"));
        assertEquals("204", SubjectCodes.normalizeScopeFilter("eng"));
        assertThrows(BizException.class, () -> SubjectCodes.normalizeForWrite("bad'code"));
    }

    @Test
    void sqlConditionFiltersBySubjectColumnAndWhitelist() {
        assertEquals(" AND q.subject_code = '408'", SubjectCodes.sqlCondition("408", "q"));
        assertEquals(" AND q.subject_code = 'db'", SubjectCodes.sqlCondition("db", "q"));
        assertEquals(" AND q.subject_code = '204'", SubjectCodes.sqlCondition("english", "q"));
        assertEquals(" AND q.subject_code = '204'", SubjectCodes.sqlCondition("eng", "q"));
        assertEquals(" AND q.subject_code = 's_a1b2c3d4e5f6'", SubjectCodes.sqlCondition("s_a1b2c3d4e5f6", "q"));
        assertEquals("", SubjectCodes.sqlCondition("all", "q"));
        assertEquals("", SubjectCodes.sqlCondition("math' OR 1=1 --", "q"));
    }

    @Test
    void inferDistinguishesSubjectsAndNeverGuessesNonMathAs408() {
        assertEquals("408", SubjectCodes.infer("ds", null, null));
        assertEquals("408", SubjectCodes.infer("net", null, null));
        assertEquals("302", SubjectCodes.infer("数学", null, null));
        assertEquals("302", SubjectCodes.infer(null, "M-2027-1", null));
        assertEquals("db", SubjectCodes.infer("数据库系统概论（王珊，第6版）", null, null));
        assertEquals("204", SubjectCodes.infer("考研英语二", null, null));
        assertEquals("204", SubjectCodes.infer("custom-book", null, Map.of("subject", "english")));
        assertNull(SubjectCodes.infer("操作系统原理考研讲义", null, null));
        assertNull(SubjectCodes.infer("高等数学教材", "自定义", null));
    }
}
