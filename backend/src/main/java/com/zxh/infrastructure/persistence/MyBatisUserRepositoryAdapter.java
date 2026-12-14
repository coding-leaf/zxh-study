package com.zxh.infrastructure.persistence;

import com.zxh.domain.auth.User;
import com.zxh.domain.auth.UserRole;
import com.zxh.domain.auth.UserStatus;
import com.zxh.domain.port.UserRepositoryPort;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Optional;
import java.util.OptionalInt;

@Component
public class MyBatisUserRepositoryAdapter implements UserRepositoryPort {

    private final UserMapper userMapper;

    public MyBatisUserRepositoryAdapter(UserMapper userMapper) {
        this.userMapper = userMapper;
    }

    @Override
    public Optional<User> findById(long userId) {
        UserRecord record = userMapper.findById(userId);
        return record == null ? Optional.empty() : Optional.of(toDomain(record));
    }

    @Override
    public Optional<User> findByUsername(String username) {
        UserRecord record = userMapper.findByUsername(username);
        return record == null ? Optional.empty() : Optional.of(toDomain(record));
    }

    @Override
    public User insert(User user) {
        Instant now = Instant.now();
        Instant createdAt = user.createdAt() != null ? user.createdAt() : now;
        Instant updatedAt = user.updatedAt() != null ? user.updatedAt() : now;

        UserRecord record = new UserRecord();
        record.setUsername(user.username());
        record.setEmail(user.email());
        record.setPasswordHash(user.passwordHash());
        record.setRole(user.role().name());
        record.setInstitutionId(user.institutionId());
        record.setTokenVersion(user.tokenVersion());
        record.setStatus(user.status().name());
        record.setCreatedAt(createdAt);
        record.setUpdatedAt(updatedAt);

        userMapper.insert(record);
        return toDomain(record);
    }

    @Override
    public OptionalInt incrementTokenVersion(long userId) {
        int updatedRows = userMapper.incrementTokenVersion(userId);
        if (updatedRows == 0) {
            return OptionalInt.empty();
        }
        Integer currentVersion = userMapper.findTokenVersionById(userId);
        return currentVersion == null ? OptionalInt.empty() : OptionalInt.of(currentVersion);
    }

    private static User toDomain(UserRecord record) {
        return new User(
                record.getUserId(),
                record.getUsername(),
                record.getEmail(),
                record.getPasswordHash(),
                UserRole.valueOf(record.getRole()),
                record.getInstitutionId(),
                record.getTokenVersion(),
                UserStatus.valueOf(record.getStatus()),
                record.getCreatedAt(),
                record.getUpdatedAt()
        );
    }
}
