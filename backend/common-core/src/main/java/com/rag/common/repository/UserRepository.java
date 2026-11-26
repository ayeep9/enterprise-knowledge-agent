package com.rag.common.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.rag.common.entity.UserEntity;

/**
 * 用户表 Repository（P1：仅启动时种子写入与查询；P30 增加跨租户登录查询）。
 */
public interface UserRepository extends JpaRepository<UserEntity, String> {

    /**
     * 跨租户按 userId 查用户（登录时尚未确定租户，必须绕过 @TenantId 过滤）。
     *
     * @param userId 用户 ID
     * @return 用户
     */
    @Query(value = "SELECT * FROM users WHERE user_id = :userId", nativeQuery = true)
    Optional<UserEntity> findAnyTenantById(@Param("userId") String userId);
}