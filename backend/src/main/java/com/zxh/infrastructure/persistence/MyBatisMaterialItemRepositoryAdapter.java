package com.zxh.infrastructure.persistence;

import com.zxh.domain.common.NodeRef;
import com.zxh.domain.common.NodeType;
import com.zxh.domain.material.MaterialItem;
import com.zxh.domain.material.MaterialItemNodeRef;
import com.zxh.domain.material.MaterialItemType;
import com.zxh.domain.material.NodeRelationSource;
import com.zxh.domain.port.MaterialItemRepositoryPort;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Component
public class MyBatisMaterialItemRepositoryAdapter implements MaterialItemRepositoryPort {

    private static final int NODE_REF_BATCH_SIZE = 200;

    private final MaterialItemMapper materialItemMapper;

    public MyBatisMaterialItemRepositoryAdapter(MaterialItemMapper materialItemMapper) {
        this.materialItemMapper = materialItemMapper;
    }

    @Override
    public List<MaterialItemWithRefs> replaceAllByMaterialId(long materialId, List<MaterialItemWithRefs> items) {
        materialItemMapper.deleteByMaterialId(materialId);
        if (items == null || items.isEmpty()) {
            return List.of();
        }

        List<MaterialItem> persistedItems = new ArrayList<>(items.size());
        List<MaterialItemNodeRefRecord> nodeRefsToInsert = new ArrayList<>();
        Set<String> seenNodeRefKeys = new HashSet<>();

        for (MaterialItemWithRefs entry : items) {
            Objects.requireNonNull(entry, "MaterialItemWithRefs entry must not be null");
            MaterialItem item = entry.item();
            if (item.materialId() > 0 && item.materialId() != materialId) {
                throw new IllegalArgumentException(
                        "MaterialItem.materialId=" + item.materialId() + " does not match target materialId=" + materialId
                );
            }
            MaterialItemRecord record = toItemRecord(materialId, item);
            MaterialItemRecord inserted = materialItemMapper.insert(record);
            if (inserted == null) {
                throw new IllegalStateException("MaterialItemMapper.insert returned null");
            }
            MaterialItem persisted = toDomain(inserted);
            persistedItems.add(persisted);

            for (MaterialItemNodeRef ref : entry.nodeRefs()) {
                String dedupKey = persisted.itemId() + ":" + ref.targetNodeType().name() + ":" + ref.targetNodeId();
                if (!seenNodeRefKeys.add(dedupKey)) {
                    continue;
                }
                MaterialItemNodeRefRecord refRecord = new MaterialItemNodeRefRecord();
                refRecord.setItemId(persisted.itemId());
                refRecord.setEnrollmentId(ref.enrollmentId() > 0 ? ref.enrollmentId() : persisted.enrollmentId());
                refRecord.setTargetNodeType(ref.targetNodeType().name());
                refRecord.setTargetNodeId(ref.targetNodeId());
                refRecord.setRelationSource(ref.relationSource().name());
                refRecord.setRelevanceWeight(ref.relevanceWeight());
                nodeRefsToInsert.add(refRecord);
            }
        }

        Map<Long, List<MaterialItemNodeRef>> refsByItemId = new LinkedHashMap<>();
        if (!nodeRefsToInsert.isEmpty()) {
            for (int start = 0; start < nodeRefsToInsert.size(); start += NODE_REF_BATCH_SIZE) {
                int end = Math.min(start + NODE_REF_BATCH_SIZE, nodeRefsToInsert.size());
                List<MaterialItemNodeRefRecord> persistedRefs =
                        materialItemMapper.insertNodeRefsBatch(nodeRefsToInsert.subList(start, end));
                if (persistedRefs != null) {
                    for (MaterialItemNodeRefRecord refRecord : persistedRefs) {
                        MaterialItemNodeRef domainRef = toDomain(refRecord);
                        refsByItemId.computeIfAbsent(domainRef.itemId(), ignored -> new ArrayList<>()).add(domainRef);
                    }
                }
            }
        }

        persistedItems.sort(Comparator.comparingInt(MaterialItem::itemSeq).thenComparingLong(MaterialItem::itemId));
        List<MaterialItemWithRefs> result = new ArrayList<>(persistedItems.size());
        for (MaterialItem item : persistedItems) {
            result.add(new MaterialItemWithRefs(item, refsByItemId.getOrDefault(item.itemId(), List.of())));
        }
        return List.copyOf(result);
    }

    @Override
    public List<MaterialItem> findByMaterialId(long materialId) {
        List<MaterialItemRecord> records = materialItemMapper.findByMaterialId(materialId);
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        return records.stream().map(MyBatisMaterialItemRepositoryAdapter::toDomain).toList();
    }

    @Override
    public List<MaterialItemWithRefs> findWithNodeRefsByMaterialId(long materialId) {
        List<MaterialItem> items = findByMaterialId(materialId);
        if (items.isEmpty()) {
            return List.of();
        }
        List<Long> itemIds = items.stream().map(MaterialItem::itemId).toList();
        Map<Long, List<MaterialItemNodeRef>> refsByItemId = findNodeRefsByItemIds(itemIds);
        return items.stream()
                .map(item -> new MaterialItemWithRefs(item, refsByItemId.getOrDefault(item.itemId(), List.of())))
                .toList();
    }

    @Override
    public List<MaterialItem> findByItemIds(Collection<Long> itemIds) {
        List<Long> normalizedIds = normalizeIds(itemIds);
        if (normalizedIds.isEmpty()) {
            return List.of();
        }
        List<MaterialItemRecord> records = materialItemMapper.findByItemIds(normalizedIds);
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        return records.stream().map(MyBatisMaterialItemRepositoryAdapter::toDomain).toList();
    }

    @Override
    public Map<Long, List<MaterialItemNodeRef>> findNodeRefsByItemIds(Collection<Long> itemIds) {
        List<Long> normalizedIds = normalizeIds(itemIds);
        if (normalizedIds.isEmpty()) {
            return Map.of();
        }
        List<MaterialItemNodeRefRecord> records = materialItemMapper.findNodeRefsByItemIds(normalizedIds);
        if (records == null || records.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<MaterialItemNodeRef>> grouped = new LinkedHashMap<>();
        for (MaterialItemNodeRefRecord record : records) {
            MaterialItemNodeRef ref = toDomain(record);
            grouped.computeIfAbsent(ref.itemId(), ignored -> new ArrayList<>()).add(ref);
        }
        Map<Long, List<MaterialItemNodeRef>> immutable = new LinkedHashMap<>(grouped.size());
        for (Map.Entry<Long, List<MaterialItemNodeRef>> entry : grouped.entrySet()) {
            immutable.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        return Map.copyOf(immutable);
    }

    @Override
    public boolean insertNodeRefIfAbsent(MaterialItemNodeRef ref) {
        Objects.requireNonNull(ref, "ref must not be null");
        MaterialItemNodeRefRecord record = new MaterialItemNodeRefRecord();
        record.setItemId(ref.itemId());
        record.setEnrollmentId(ref.enrollmentId());
        record.setTargetNodeType(ref.targetNodeType().name());
        record.setTargetNodeId(ref.targetNodeId());
        record.setRelationSource(ref.relationSource().name());
        record.setRelevanceWeight(ref.relevanceWeight());
        return materialItemMapper.insertNodeRefIfAbsent(record) > 0;
    }

    @Override
    public Map<NodeRef, Integer> countMountedItemsByEnrollmentId(long enrollmentId) {
        List<NodeMountedCountRecord> rows = materialItemMapper.countMountedItemsByEnrollmentId(enrollmentId);
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        Map<NodeRef, Integer> counts = new LinkedHashMap<>(rows.size());
        for (NodeMountedCountRecord row : rows) {
            if (row.getTargetNodeType() != null && row.getTargetNodeId() != null && row.getTargetNodeId() > 0) {
                counts.put(new NodeRef(NodeType.valueOf(row.getTargetNodeType()), row.getTargetNodeId()), row.getMountedItemCount());
            }
        }
        return Map.copyOf(counts);
    }

    private static List<Long> normalizeIds(Collection<Long> itemIds) {
        if (itemIds == null || itemIds.isEmpty()) {
            return List.of();
        }
        Set<Long> unique = new LinkedHashSet<>();
        for (Long id : itemIds) {
            if (id != null && id > 0) {
                unique.add(id);
            }
        }
        return List.copyOf(unique);
    }

    private static MaterialItemRecord toItemRecord(long materialId, MaterialItem item) {
        MaterialItemRecord record = new MaterialItemRecord();
        record.setMaterialId(materialId);
        record.setEnrollmentId(item.enrollmentId());
        record.setStudentId(item.studentId());
        record.setItemSeq(item.itemSeq());
        record.setItemType(item.itemType().name());
        record.setSourceLocator(item.sourceLocator());
        record.setRawContent(item.rawContent());
        record.setHasIdentifiableAttempt(item.hasIdentifiableAttempt());
        return record;
    }

    private static MaterialItem toDomain(MaterialItemRecord record) {
        return new MaterialItem(
                record.getItemId(),
                record.getMaterialId(),
                record.getEnrollmentId(),
                record.getStudentId(),
                record.getItemSeq(),
                MaterialItemType.valueOf(record.getItemType()),
                record.getSourceLocator(),
                record.getRawContent(),
                record.isHasIdentifiableAttempt(),
                record.getCreatedAt(),
                record.getUpdatedAt()
        );
    }

    private static MaterialItemNodeRef toDomain(MaterialItemNodeRefRecord record) {
        return new MaterialItemNodeRef(
                record.getRefId(),
                record.getItemId(),
                record.getEnrollmentId(),
                new NodeRef(NodeType.valueOf(record.getTargetNodeType()), record.getTargetNodeId()),
                NodeRelationSource.valueOf(record.getRelationSource()),
                record.getRelevanceWeight(),
                record.getCreatedAt(),
                record.getUpdatedAt()
        );
    }
}
