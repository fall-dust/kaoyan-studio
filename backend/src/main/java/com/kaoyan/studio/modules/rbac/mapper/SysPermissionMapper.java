package com.kaoyan.studio.modules.rbac.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.kaoyan.studio.modules.rbac.entity.SysPermission;
import org.apache.ibatis.annotations.*;

import java.util.List;

@Mapper
public interface SysPermissionMapper extends BaseMapper<SysPermission> {
    @Select("SELECT permission_code FROM studio_sys_role_permission WHERE role_id = #{roleId}")
    List<String> findPermCodesByRoleId(Long roleId);

    @Insert("INSERT IGNORE INTO studio_sys_role_permission(role_id, permission_code) VALUES(#{roleId}, #{permCode})")
    void addRolePerm(@Param("roleId") Long roleId, @Param("permCode") String permCode);

    @Delete("DELETE FROM studio_sys_role_permission WHERE role_id = #{roleId}")
    void clearRolePerms(Long roleId);
}
