package com.zxh.domain.port;

import com.zxh.domain.auth.User;

import java.util.Optional;
import java.util.OptionalInt;

public interface UserRepositoryPort {

    Optional<User> findById(long userId);

    Optional<User> findByUsername(String username);

    User insert(User user);

    OptionalInt incrementTokenVersion(long userId);
}
