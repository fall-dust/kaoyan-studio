package com.kaoyan.studio.modules.paper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kaoyan.studio.common.BizException;
import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.bank.entity.Bank;
import com.kaoyan.studio.modules.bank.mapper.BankMapper;
import com.kaoyan.studio.modules.paper.entity.Paper;
import com.kaoyan.studio.modules.paper.entity.ViewDef;
import com.kaoyan.studio.modules.paper.mapper.PaperMapper;
import com.kaoyan.studio.modules.paper.mapper.ViewDefMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
public class PaperService {
    private final PaperMapper paperMapper;
    private final BankMapper bankMapper;
    private final ViewDefMapper viewDefMapper;
    private final JdbcTemplate jdbc;

    public PaperService(PaperMapper paperMapper, BankMapper bankMapper, ViewDefMapper viewDefMapper, JdbcTemplate jdbc) {
        this.paperMapper = paperMapper;
        this.bankMapper = bankMapper;
        this.viewDefMapper = viewDefMapper;
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> listPapers() {
        List<Paper> papers = paperMapper.selectList(new LambdaQueryWrapper<Paper>().orderByAsc(Paper::getYear, Paper::getId));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Paper p : papers) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.getId());
            m.put("code", p.getCode());
            m.put("title", p.getTitle());
            m.put("year", p.getYear());
            m.put("category", p.getCategory());
            m.put("headline", p.getHeadline());
            m.put("fullScore", p.getFullScore());
            m.put("viewKey", p.getViewKey());
            m.put("scoreRule", p.getScoreRuleJson());
            List<Map<String, Object>> banks = jdbc.queryForList("SELECT id, name, kind FROM studio_bank WHERE paper_id = ?", p.getId());
            m.put("banks", banks);
            Integer count = banks.isEmpty() ? 0 : jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank_item WHERE bank_id=?", Integer.class, banks.get(0).get("id"));
            m.put("questionCount", count == null ? 0 : count);
            List<Map<String, Object>> scoreRow = CurrentUser.uidOrNull() == null ? List.of()
                    : jdbc.queryForList("SELECT earned, graded_at FROM studio_paper_score WHERE uid=? AND paper_id=?", CurrentUser.uidOrNull(), p.getId());
            m.put("myScore", scoreRow.isEmpty() ? null : scoreRow.get(0));
            out.add(m);
        }
        return out;
    }

    @Transactional
    public Paper savePaper(Paper body) {
        if (body.getTitle() == null || body.getTitle().isBlank()) throw new BizException("试卷名称不能为空");
        if (body.getCode() == null || body.getCode().isBlank()) body.setCode("p-" + UUID.randomUUID().toString().substring(0, 8));
        if (body.getFullScore() == null) body.setFullScore(new java.math.BigDecimal("150"));
        if (body.getId() == null) {
            if (paperMapper.selectCount(new LambdaQueryWrapper<Paper>().eq(Paper::getCode, body.getCode())) > 0) {
                body.setCode(body.getCode() + "-" + UUID.randomUUID().toString().substring(0, 4));
            }
            paperMapper.insert(body);
        } else {
            paperMapper.updateById(body);
        }

        // 保证同名试卷库存在（一试卷对应一个同名题库，题库本身无 paper 归属耦合、可独立存在）
        List<Bank> existing = bankMapper.selectList(new LambdaQueryWrapper<Bank>().eq(Bank::getPaperId, body.getId()).last("LIMIT 1"));
        Bank bank;
        if (existing.isEmpty()) {
            bank = new Bank();
            bank.setCode("paper-bank-" + body.getCode());
            bank.setName(body.getTitle());
            bank.setKind("PAPER");
            bank.setPaperId(body.getId());
            bank.setColor("#224D48");
            bank.setDescr("由试卷「" + body.getTitle() + "」对应生成的同名题库");
            bank.setBuiltin(false);
            bank.setSortOrder(0);
            bankMapper.insert(bank);
        } else {
            bank = existing.get(0);
            if (!Objects.equals(bank.getName(), body.getTitle())) {
                bank.setName(body.getTitle());
                bankMapper.updateById(bank);
            }
        }

        // 保证同名整卷视图存在并默认整库挂载同名库
        String vk = body.getViewKey();
        if (vk == null || vk.isBlank()) {
            vk = "paper-" + body.getCode();
            body.setViewKey(vk);
            paperMapper.updateById(body);
        }
        List<ViewDef> views = viewDefMapper.selectList(new LambdaQueryWrapper<ViewDef>().eq(ViewDef::getViewKey, vk));
        ViewDef vd;
        if (views.isEmpty()) {
            vd = new ViewDef();
            vd.setViewKey(vk);
            vd.setName(body.getTitle());
            vd.setIcon("FileText");
            vd.setRenderer("exam");
            vd.setKind("PAPER");
            vd.setPaperId(body.getId());
            vd.setEnabled(true);
            vd.setSortOrder(0);
            vd.setCreatedBy(CurrentUser.uidOrNull());
            viewDefMapper.insert(vd);
            jdbc.update("INSERT IGNORE INTO studio_view_bank(view_id, bank_id, sort_order) VALUES(?,?,0)", vd.getId(), bank.getId());
        }
        Integer cnt = jdbc.queryForObject("SELECT COUNT(*) FROM studio_bank_item WHERE bank_id=?", Integer.class, bank.getId());
        jdbc.update("UPDATE studio_paper SET q_count=? WHERE id=?", cnt == null ? 0 : cnt, body.getId());
        body.setQCount(cnt == null ? 0 : cnt);
        return body;
    }
}
