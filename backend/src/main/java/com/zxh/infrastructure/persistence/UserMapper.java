package com.zxh.infrastructure.persistence;

import org.apache.ibatis.annotations.Param;

public interface UserMapper {

    UserRecord findById(@Param("userId") long userId);

    UserRecord findByUsername(@Param("username") String username);

    int insert(UserRecord record);

    int incrementTokenVersion(@Param("userId") long userId);

    Integer findTokenVersionById(@Param("userId") long userId);
}
