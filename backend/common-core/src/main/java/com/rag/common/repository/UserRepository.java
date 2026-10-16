package com.rag.common.repository;

import com.rag.common.entity.UserEntity;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 用户表 Repository（P1：仅启动时种子写入与查询）。
 */
public interface UserRepository extends JpaRepository<UserEntity, String> {
}
