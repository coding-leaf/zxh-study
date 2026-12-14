package com.zxh.domain.port;

import com.zxh.domain.common.NodeRef;
import com.zxh.domain.material.MaterialItem;
import com.zxh.domain.material.MaterialItemNodeRef;

import java.util.Collection;
import java.util.List;
import java.util.Map;

public interface MaterialItemRepositoryPort {

    record MaterialItemWithRefs(
            MaterialItem item,
            List<MaterialItemNodeRef> nodeRefs
    ) {
        public MaterialItemWithRefs {
            if (item == null) {
                throw new IllegalArgumentException("item must not be null");
            }
            nodeRefs = nodeRefs == null ? List.of() : List.copyOf(nodeRefs);
        }
    }

    /**
     * Atomically replaces all material_items (and their material_item_node_refs) for the given materialId
     * within the caller's active transaction. Deletes existing items first, inserts new items (capturing
     * DB-generated itemIds), binds those itemIds to each item's nodeRefs and batch inserts them, returning
     * persisted items with their persisted nodeRefs ordered by itemSeq ASC.
     */
    List<MaterialItemWithRefs> replaceAllByMaterialId(long materialId, List<MaterialItemWithRefs> items);

    /**
     * Finds all items belonging to a material ordered by item_seq ASC.
     */
    List<MaterialItem> findByMaterialId(long materialId);

    /**
     * Finds all items belonging to a material ordered by item_seq ASC along with their mounted node refs.
     */
    List<MaterialItemWithRefs> findWithNodeRefsByMaterialId(long materialId);

    /**
     * Batch fetches items by their itemIds.
     */
    List<MaterialItem> findByItemIds(Collection<Long> itemIds);

    /**
     * Batch fetches node refs for the given itemIds, grouped by itemId.
     */
    Map<Long, List<MaterialItemNodeRef>> findNodeRefsByItemIds(Collection<Long> itemIds);

    /**
     * Idempotently inserts a material_item_node_refs row (ON CONFLICT (item_id, target_node_type, target_node_id) DO NOTHING).
     * Returns true if a new row was inserted, false if the mounting already existed.
     */
    boolean insertNodeRefIfAbsent(MaterialItemNodeRef ref);

    /**
     * Counts mounted material items per NodeRef (COURSE_NODE and PERSONAL_EXT_NODE) for an enrollment
     * in a single GROUP BY query.
     */
    Map<NodeRef, Integer> countMountedItemsByEnrollmentId(long enrollmentId);
}
