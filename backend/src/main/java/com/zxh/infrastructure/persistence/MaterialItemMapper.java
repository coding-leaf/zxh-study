package com.zxh.infrastructure.persistence;

import org.apache.ibatis.annotations.Param;

import java.util.List;

public interface MaterialItemMapper {

    int deleteByMaterialId(@Param("materialId") long materialId);

    MaterialItemRecord insert(MaterialItemRecord record);

    List<MaterialItemNodeRefRecord> insertNodeRefsBatch(@Param("refs") List<MaterialItemNodeRefRecord> refs);

    List<MaterialItemRecord> findByMaterialId(@Param("materialId") long materialId);

    List<MaterialItemRecord> findByItemIds(@Param("itemIds") List<Long> itemIds);

    List<MaterialItemNodeRefRecord> findNodeRefsByItemIds(@Param("itemIds") List<Long> itemIds);

    int insertNodeRefIfAbsent(MaterialItemNodeRefRecord record);

    List<NodeMountedCountRecord> countMountedItemsByEnrollmentId(@Param("enrollmentId") long enrollmentId);
}
