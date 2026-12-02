package com.aihub.system.mapper;

import com.aihub.system.entity.HubIdentity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface HubIdentityMapper extends BaseMapper<HubIdentity> {

    /** 取当前在用的身份。单实例部署，取第一条 ACTIVE 即可。 */
    @Select("SELECT * FROM hub_identity WHERE status = 'ACTIVE' ORDER BY id LIMIT 1")
    HubIdentity selectActive();

    @Select("SELECT * FROM hub_identity WHERE employee_no = #{employeeNo}")
    HubIdentity selectByEmployeeNo(@Param("employeeNo") String employeeNo);

    /**
     * 单独更新模型。不整行 updateById 是为了避免把用户在别处改的字段冲掉，
     * 也避开 MyBatis-Plus updateById 跳过 null 字段的老问题。
     */
    @Update("UPDATE hub_identity SET llm_provider = #{provider}, llm_model = #{model}, "
            + "updated_at = NOW(3) WHERE id = #{id}")
    int updateModel(@Param("id") Long id, @Param("provider") String provider, @Param("model") String model);
}
