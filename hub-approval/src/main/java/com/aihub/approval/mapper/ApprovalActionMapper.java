package com.aihub.approval.mapper;

import com.aihub.approval.entity.ApprovalAction;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ApprovalActionMapper extends BaseMapper<ApprovalAction> {

    @Select("SELECT * FROM hub_approval_action WHERE approval_id = #{id} ORDER BY id")
    List<ApprovalAction> selectByApproval(@Param("id") Long approvalId);
}
