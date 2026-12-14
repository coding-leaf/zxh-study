package com.zxh.infrastructure.persistence;

import com.zxh.domain.course.PersonalExtensionMountType;
import com.zxh.domain.course.PersonalExtensionNode;
import com.zxh.domain.port.PersonalExtensionNodeRepositoryPort;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Component
public class MyBatisPersonalExtensionNodeRepositoryAdapter implements PersonalExtensionNodeRepositoryPort {

    private final PersonalExtensionNodeMapper personalExtensionNodeMapper;

    public MyBatisPersonalExtensionNodeRepositoryAdapter(PersonalExtensionNodeMapper personalExtensionNodeMapper) {
        this.personalExtensionNodeMapper = personalExtensionNodeMapper;
    }

    @Override
    public PersonalExtensionNode insertOrReuseActive(PersonalExtensionNode node) {
        Objects.requireNonNull(node, "node must not be null");
        if (node.archived()) {
            throw new IllegalArgumentException("insertOrReuseActive requires an active PersonalExtensionNode");
        }
        String trimmedTitle = node.title().trim();

        PersonalExtensionNodeRecord record = new PersonalExtensionNodeRecord();
        record.setEnrollmentId(node.enrollmentId());
        record.setStudentId(node.studentId());
        record.setTitle(trimmedTitle);
        record.setDescription(node.description());
        record.setMountType(node.mountType().name());
        record.setAnchorCourseNodeId(node.anchorCourseNodeId());

        PersonalExtensionNodeRecord inserted = personalExtensionNodeMapper.insertIfAbsent(record);
        if (inserted != null) {
            return toDomain(inserted);
        }

        PersonalExtensionNodeRecord existing =
                personalExtensionNodeMapper.findActiveByEnrollmentAndNormalizedTitle(node.enrollmentId(), trimmedTitle);
        if (existing != null) {
            return toDomain(existing);
        }

        // Handle rare race where the conflicting active node was archived before follow-up lookup.
        PersonalExtensionNodeRecord retriedInsert = personalExtensionNodeMapper.insertIfAbsent(record);
        if (retriedInsert != null) {
            return toDomain(retriedInsert);
        }

        PersonalExtensionNodeRecord retriedExisting =
                personalExtensionNodeMapper.findActiveByEnrollmentAndNormalizedTitle(node.enrollmentId(), trimmedTitle);
        if (retriedExisting != null) {
            return toDomain(retriedExisting);
        }

        throw new IllegalStateException(
                "Unable to insert or locate active personal_extension_node for enrollmentId="
                        + node.enrollmentId() + ", title=" + trimmedTitle
        );
    }

    @Override
    public Optional<PersonalExtensionNode> findById(long extNodeId) {
        PersonalExtensionNodeRecord record = personalExtensionNodeMapper.findById(extNodeId);
        return record == null ? Optional.empty() : Optional.of(toDomain(record));
    }

    @Override
    public Optional<PersonalExtensionNode> findActiveByEnrollmentAndNormalizedTitle(long enrollmentId, String title) {
        if (title == null || title.isBlank()) {
            return Optional.empty();
        }
        PersonalExtensionNodeRecord record =
                personalExtensionNodeMapper.findActiveByEnrollmentAndNormalizedTitle(enrollmentId, title.trim());
        return record == null ? Optional.empty() : Optional.of(toDomain(record));
    }

    @Override
    public List<PersonalExtensionNode> findActiveByEnrollmentId(long enrollmentId) {
        List<PersonalExtensionNodeRecord> records = personalExtensionNodeMapper.findActiveByEnrollmentId(enrollmentId);
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        return records.stream().map(MyBatisPersonalExtensionNodeRepositoryAdapter::toDomain).toList();
    }

    @Override
    public List<PersonalExtensionNode> findAllByEnrollmentId(long enrollmentId) {
        List<PersonalExtensionNodeRecord> records = personalExtensionNodeMapper.findAllByEnrollmentId(enrollmentId);
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        return records.stream().map(MyBatisPersonalExtensionNodeRepositoryAdapter::toDomain).toList();
    }

    @Override
    public Optional<PersonalExtensionNode> archive(long enrollmentId, long extNodeId) {
        PersonalExtensionNodeRecord archived = personalExtensionNodeMapper.archive(enrollmentId, extNodeId);
        return archived == null ? Optional.empty() : Optional.of(toDomain(archived));
    }

    private static PersonalExtensionNode toDomain(PersonalExtensionNodeRecord record) {
        return new PersonalExtensionNode(
                record.getExtNodeId(),
                record.getEnrollmentId(),
                record.getStudentId(),
                record.getTitle(),
                record.getDescription(),
                PersonalExtensionMountType.valueOf(record.getMountType()),
                record.getAnchorCourseNodeId(),
                record.isArchived(),
                record.getArchivedAt(),
                record.getCreatedAt(),
                record.getUpdatedAt()
        );
    }
}
