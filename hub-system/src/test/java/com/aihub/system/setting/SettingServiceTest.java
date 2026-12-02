package com.aihub.system.setting;

import com.aihub.common.BusinessException;
import com.aihub.system.setting.entity.Setting;
import com.aihub.system.setting.mapper.SettingMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 设置服务的关键行为。
 *
 * <p>重点不在"能存能取"，而在三条边界：权重合计必须是 100、超范围要拒绝、
 * 改完之后 {@code intValue} 立刻读到新值（页面保存后调度器就得按新权重跑）。
 *
 * <p>用 Mockito 而不是手写一个 {@code InMemoryMapper implements SettingMapper}：
 * {@code BaseMapper} 的抽象方法会随 MyBatis-Plus 版本增减（3.5.18 就新增了带
 * {@code ResultHandler} 的 selectObjs），手写实现会在下一次升级时突然编不过，
 * 而那种编译错误跟被测逻辑毫无关系。
 */
class SettingServiceTest {

    private Map<String, Setting> rows;
    private SettingService service;

    @BeforeEach
    void setUp() {
        rows = new LinkedHashMap<>();
        put("dispatch.weight.capability", "40", Setting.TYPE_INT, 0, 100);
        put("dispatch.weight.success", "25", Setting.TYPE_INT, 0, 100);
        put("dispatch.weight.load", "15", Setting.TYPE_INT, 0, 100);
        put("dispatch.weight.preference", "12", Setting.TYPE_INT, 0, 100);
        put("dispatch.weight.cost", "8", Setting.TYPE_INT, 0, 100);
        put("dispatch.retry.max", "2", Setting.TYPE_INT, 0, 10);
        put("dispatch.timeout.minutes", "30", Setting.TYPE_INT, 1, 480);
        service = new SettingService(mapper());
        service.reload();
    }

    private void put(String key, String val, String type, Integer min, Integer max) {
        Setting s = new Setting();
        s.setSettingKey(key);
        s.setSettingVal(val);
        s.setValType(type);
        s.setGroupName("dispatch");
        s.setLabel(key);
        s.setHint("");
        s.setBuiltin(1);
        s.setMinVal(min == null ? null : BigDecimal.valueOf(min));
        s.setMaxVal(max == null ? null : BigDecimal.valueOf(max));
        rows.put(key, s);
    }

    /** 每次调用都新建桩，读取时直接看 rows 的当前内容，等同于一个内存表。 */
    private SettingMapper mapper() {
        SettingMapper m = mock(SettingMapper.class);
        when(m.selectAll()).thenAnswer(inv -> new ArrayList<>(rows.values()));
        when(m.selectByGroup(anyString())).thenAnswer(inv -> new ArrayList<>(rows.values()));
        when(m.selectByKey(anyString())).thenAnswer(inv -> rows.get(inv.<String>getArgument(0)));
        when(m.updateValue(anyString(), anyString(), anyString())).thenAnswer(inv -> {
            Setting s = rows.get(inv.<String>getArgument(0));
            if (s == null) {
                return 0;
            }
            s.setSettingVal(inv.getArgument(1));
            s.setUpdatedBy(inv.getArgument(2));
            return 1;
        });
        return m;
    }

    @Test
    void readsValueFromCache() {
        assertEquals(40, service.intValue(SettingService.W_CAPABILITY, -1));
        assertEquals(2, service.intValue(SettingService.RETRY_MAX, -1));
    }

    @Test
    void missingKeyFallsBackToDefault() {
        assertEquals(999, service.intValue("no.such.key", 999));
    }

    @Test
    void unparsableValueFallsBackToDefault() {
        rows.get("dispatch.retry.max").setSettingVal("两次");
        service.reload();
        assertEquals(2, service.intValue(SettingService.RETRY_MAX, 2),
                "库里是脏值时要用默认值，不能让调度崩");
    }

    @Test
    void updateTakesEffectImmediately() {
        service.update(SettingService.RETRY_MAX, "5", "admin");
        // 不调用 reload()：页面保存后必须立刻生效，等定时刷新会让人以为没存上
        assertEquals(5, service.intValue(SettingService.RETRY_MAX, -1));
    }

    @Test
    void rejectsValueOutsideRange() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.update(SettingService.RETRY_MAX, "99", "admin"));
        assertTrue(e.getMessage().contains("不能大于"), "应提示上限，实际：" + e.getMessage());
        assertEquals(2, service.intValue(SettingService.RETRY_MAX, -1), "被拒绝后不能改库");
    }

    @Test
    void rejectsNegativeValueBelowMin() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.update(SettingService.RETRY_MAX, "-1", "admin"));
        assertTrue(e.getMessage().contains("不能小于"), "实际：" + e.getMessage());
    }

    @Test
    void rejectsNonNumericValue() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.update(SettingService.RETRY_MAX, "两次", "admin"));
        assertTrue(e.getMessage().contains("要填数字"), "实际：" + e.getMessage());
    }

    @Test
    void rejectsEmptyNumericValue() {
        assertThrows(BusinessException.class,
                () -> service.update(SettingService.RETRY_MAX, "  ", "admin"));
    }

    /**
     * 权重合计不等于 100 必须拒绝。
     *
     * <p>这条最容易被人当成"太严格"：只把能力从 40 改成 50，其它不动，看起来完全合理。
     * 但权重是相对值 —— 合计 110 时所有候选人分数都虚高，而"新 Agent 按 60% 计"
     * 这条兜底并不会跟着涨，相对关系就变了。宁可他改两项凑够 100。
     */
    @Test
    void rejectsWeightSumNotHundred() {
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.update(SettingService.W_CAPABILITY, "50", "admin"));
        String msg = e.getMessage();
        assertTrue(msg.contains("合计必须是 100"), "实际：" + msg);
        assertTrue(msg.contains("再减 10"), "应该告诉他差多少，实际：" + msg);
        assertTrue(msg.contains("「调度规则」页"), "应指引去批量调整，实际：" + msg);
    }

    /**
     * 重新分配权重必须能一次改完。
     *
     * <p>这是写测试时才发现的真缺陷：按"每次写入后合计必须 100"的严格规则，
     * 想把能力 40→50、负载 15→5，先改哪个都会卡在中间态（110 或 90），
     * 功能"能用"但"没法用"。所以批量入口是必需的，不是优化。
     */
    @Test
    void updatesAllWeightsInOneShot() {
        Map<String, String> v = new LinkedHashMap<>();
        v.put(SettingService.W_CAPABILITY, "50");
        v.put(SettingService.W_LOAD, "5");
        service.updateWeights(v, "admin");

        assertEquals(50, service.intValue(SettingService.W_CAPABILITY, -1));
        assertEquals(5, service.intValue(SettingService.W_LOAD, -1));
        assertEquals(25, service.intValue(SettingService.W_SUCCESS, -1), "没提交的项要保持原值");
    }

    @Test
    void batchUpdateRejectsBadSumWithoutWritingAnything() {
        Map<String, String> v = new LinkedHashMap<>();
        v.put(SettingService.W_CAPABILITY, "60");
        BusinessException e = assertThrows(BusinessException.class,
                () -> service.updateWeights(v, "admin"));
        assertTrue(e.getMessage().contains("合计必须是 100"), "实际：" + e.getMessage());
        assertEquals(40, service.intValue(SettingService.W_CAPABILITY, -1),
                "整体不合法时一个键都不能写进去，否则库处在半改状态");
    }

    @Test
    void batchUpdateRejectsEmptyMap() {
        assertThrows(BusinessException.class,
                () -> service.updateWeights(Map.of(), "admin"));
    }

    @Test
    void singleWeightUpdateStillWorksWhenSumStaysHundred() {
        // 恰好合计不变的单键微调不该被拦
        rows.get(SettingService.W_COST).setSettingVal("8");
        rows.get(SettingService.W_LOAD).setSettingVal("5");
        service.reload();
        service.update(SettingService.W_CAPABILITY, "50", "admin");
        assertEquals(50, service.intValue(SettingService.W_CAPABILITY, -1));
    }

    @Test
    void unknownKeyIsNotFound() {
        assertThrows(BusinessException.class, () -> service.update("no.such.key", "1", "admin"));
    }

    @Test
    void reloadSurvivesEmptyTable() {
        rows.clear();
        service.reload();
        // 表被清空也不能让调度停摆：读不到就退回默认值
        assertEquals(40, service.intValue(SettingService.W_CAPABILITY, 40));
    }

    @Test
    void reloadSurvivesMapperFailure() {
        SettingMapper broken = mock(SettingMapper.class);
        when(broken.selectAll()).thenThrow(new IllegalStateException("Table 'ai_hub.hub_setting' doesn't exist"));
        SettingService s = new SettingService(broken);
        // 迁移还没执行时不能拖垮启动
        s.reload();
        assertEquals(30, s.intValue(SettingService.TIMEOUT_MINUTES, 30));
    }

    @Test
    void boolValueParsesCommonForms() {
        put("flag.a", "1", Setting.TYPE_BOOLEAN, null, null);
        put("flag.b", "true", Setting.TYPE_BOOLEAN, null, null);
        put("flag.c", "0", Setting.TYPE_BOOLEAN, null, null);
        service.reload();
        assertTrue(service.boolValue("flag.a", false));
        assertTrue(service.boolValue("flag.b", false));
        assertFalse(service.boolValue("flag.c", true));
    }

    @Test
    void listIsPassedThroughUnchanged() {
        // 夹具里放了 7 项（5 权重 + 重试 + 超时），不校验具体数值只校验透传
        List<Setting> all = service.listAll();
        assertEquals(7, all.size());
    }
}
