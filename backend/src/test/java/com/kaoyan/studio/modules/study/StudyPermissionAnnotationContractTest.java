package com.kaoyan.studio.modules.study;

import com.kaoyan.studio.modules.note.NoteController;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 学习闭环写接口必须强制 study:self（防止仅登录但无学习权限的账号绕过 StudyController 做题判分）。 */
class StudyPermissionAnnotationContractTest {

    private boolean requiresStudySelf(Class<?> cls, Method m) {
        PreAuthorize mp = m.getAnnotation(PreAuthorize.class);
        PreAuthorize cp = cls.getAnnotation(PreAuthorize.class);
        String a = mp != null ? mp.value() : "";
        String b = cp != null ? cp.value() : "";
        return a.contains("study:self") || b.contains("study:self");
    }

    private boolean isWriteMethod(Method m) {
        return m.getAnnotation(PostMapping.class) != null
                || m.getAnnotation(PutMapping.class) != null
                || m.getAnnotation(DeleteMapping.class) != null;
    }

    private List<Method> writeMethods(Class<?> cls) {
        List<Method> out = new ArrayList<>();
        for (Method m : cls.getDeclaredMethods()) {
            if (isWriteMethod(m)) out.add(m);
        }
        return out;
    }

    @Test
    void allStudySessionWriteEndpointsRequireStudySelf() {
        List<Method> writes = writeMethods(StudySessionController.class);
        assertTrue(writes.size() >= 8, "应覆盖 StudySessionController 至少 8 个写接口，实际=" + writes.size());
        for (Method m : writes) {
            assertTrue(requiresStudySelf(StudySessionController.class, m),
                    "缺少 study:self 注解：" + m.getName());
        }
    }

    @Test
    void allDrillRoundWriteEndpointsRequireStudySelf() {
        List<Method> writes = writeMethods(DrillRoundController.class);
        assertTrue(writes.size() >= 9, "应覆盖 DrillRoundController 至少 9 个写接口，实际=" + writes.size());
        for (Method m : writes) {
            assertTrue(requiresStudySelf(DrillRoundController.class, m),
                    "缺少 study:self 注解：" + m.getName());
        }
    }

    @Test
    void allNoteEndpointsRequireStudySelf() {
        List<Method> mapped = new ArrayList<>();
        for (Method m : NoteController.class.getDeclaredMethods()) {
            if (isWriteMethod(m) || m.getAnnotation(org.springframework.web.bind.annotation.GetMapping.class) != null) {
                mapped.add(m);
            }
        }
        assertTrue(mapped.size() >= 6, "应覆盖 NoteController 映射接口，实际=" + mapped.size());
        for (Method m : mapped) {
            assertTrue(requiresStudySelf(NoteController.class, m),
                    "笔记接口缺少 study:self：" + m.getName());
        }
    }
}
