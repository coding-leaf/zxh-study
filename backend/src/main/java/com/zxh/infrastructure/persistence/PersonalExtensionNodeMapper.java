package com.zxh.infrastructure.persistence;

import org.apache.ibatis.annotations.Param;

import java.util.List;

public interface PersonalExtensionNodeMapper {

    PersonalExtensionNodeRecord insertIfAbsent(PersonalExtensionNodeRecord record);

    PersonalExtensionNodeRecord findById(@Param("extNodeId") long extNodeId);

    PersonalExtensionNodeRecord findActiveByEnrollmentAndNormalizedTitle(
            @Param("enrollmentId") long enrollmentId,
            @Param("title") String title
    );

    List<PersonalExtensionNodeRecord> findActiveByEnrollmentId(@Param("enrollmentId") long enrollmentId);

    List<PersonalExtensionNodeRecord> findAllByEnrollmentId(@Param("enrollmentId") long enrollmentId);

    PersonalExtensionNodeRecord archive(
            @Param("enrollmentId") long enrollmentId,
            @Param("extNodeId") long extNodeId
    );
}
