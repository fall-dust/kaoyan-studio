package com.kaoyan.studio.modules.rbac.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.kaoyan.studio.modules.rbac.entity.SysUser;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface SysUserMapper extends BaseMapper<SysUser> {
    @Update("UPDATE studio_sys_user SET failed_count = 0, locked_until = NULL WHERE id = #{id}")
    int clearLockById(@Param("id") String id);
}
