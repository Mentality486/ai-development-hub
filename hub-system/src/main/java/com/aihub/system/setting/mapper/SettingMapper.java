package com.aihub.system.setting.mapper;

import com.aihub.system.setting.entity.Setting;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface SettingMapper extends BaseMapper<Setting> {

    @Select("SELECT * FROM hub_setting ORDER BY group_name, setting_key")
    List<Setting> selectAll();

    @Select("SELECT * FROM hub_setting WHERE group_name = #{group} ORDER BY setting_key")
    List<Setting> selectByGroup(@Param("group") String group);

    @Select("SELECT * FROM hub_setting WHERE setting_key = #{key}")
    Setting selectByKey(@Param("key") String key);

    /**
     * 只改值，不动标签、说明、上下限。
     *
     * <p>不用 {@code updateById}：它会跳过 null 字段（FieldStrategy.NOT_NULL），
     * 而这里要写的就是"把值更新掉、其它原样保留"，显式 SQL 比依赖字段策略清楚。
     */
    @Update("UPDATE hub_setting SET setting_val = #{val}, updated_by = #{by}, updated_at = NOW(3) "
            + "WHERE setting_key = #{key}")
    int updateValue(@Param("key") String key,
                    @Param("val") String val,
                    @Param("by") String by);
}
