package com.aihub.system.setting;

import com.aihub.common.SettingReader;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 把 {@link SettingService} 适配成 hub-common 的只读接口。
 *
 * <p>存在的唯一原因是模块方向：hub-task 需要读权重，但不能依赖 hub-system。
 * 这里只做转发，不加任何逻辑 —— 逻辑一旦分两处，就会出现"页面上算 100、
 * 调度器算 95"这种最难查的偏差。
 */
@Component
@RequiredArgsConstructor
public class SettingReaderImpl implements SettingReader {

    private final SettingService settingService;

    @Override
    public int intValue(String key, int fallback) {
        return settingService.intValue(key, fallback);
    }

    @Override
    public boolean boolValue(String key, boolean fallback) {
        return settingService.boolValue(key, fallback);
    }
}
