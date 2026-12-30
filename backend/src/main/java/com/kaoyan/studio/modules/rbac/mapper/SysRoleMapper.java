package com.kaoyan.studio.modules.rbac.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.kaoyan.studio.modules.rbac.entity.SysRole;
import org.apache.ibatis.annotations.*;

import java.util.List;

@Mapper
public interface SysRoleMapper extends BaseMapper<SysRole> {
    @Select("SELECT role_id FROM studio_sys_user_role WHERE user_id = #{userId}")
    List<Long> findRoleIdsByUserId(String userId);

    @Insert("INSERT IGNORE INTO studio_sys_user_role(user_id, role_id) VALUES(#{userId}, #{roleId})")
    void addUserRole(@Param("userId") String userId, @Param("roleId") Long roleId);

    @Delete("DELETE FROM studio_sys_user_role WHERE user_id = #{userId}")
    void clearUserRoles(String userId);

    @Select("SELECT r.code FROM studio_sys_role r JOIN studio_sys_user_role ur ON ur.role_id = r.id WHERE ur.user_id = #{userId}")
    List<String> findRoleCodesByUserId(String userId);

    @Select("SELECT user_id FROM studio_sys_user_role WHERE role_id = #{roleId}")
    List<String> findUserIdsByRoleId(Long roleId);
}
