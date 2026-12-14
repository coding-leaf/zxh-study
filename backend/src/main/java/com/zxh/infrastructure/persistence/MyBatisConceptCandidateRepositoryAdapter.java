package com.zxh.infrastructure.persistence;

import com.zxh.domain.material.ConceptCandidate;
import com.zxh.domain.material.ConceptCandidateStatus;
import com.zxh.domain.port.ConceptCandidateRepositoryPort;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Component
public class MyBatisConceptCandidateRepositoryAdapter implements ConceptCandidateRepositoryPort {

    private static final int BATCH_SIZE = 200;

    private final ConceptCandidateMapper conceptCandidateMapper;

    public MyBatisConceptCandidateRepositoryAdapter(ConceptCandidateMapper conceptCandidateMapper) {
        this.conceptCandidateMapper = conceptCandidateMapper;
    }

    @Override
    public int deleteBySourceMaterialId(long sourceMaterialId) {
        return conceptCandidateMapper.deleteBySourceMaterialId(sourceMaterialId);
    }

    @Override
    public void insertBatch(List<ConceptCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return;
        }
        List<ConceptCandidateRecord> records = new ArrayList<>(candidates.size());
        for (ConceptCandidate candidate : candidates) {
            Objects.requireNonNull(candidate, "candidate must not be null");
            ConceptCandidateRecord record = new ConceptCandidateRecord();
            record.setEnrollmentId(candidate.enrollmentId());
            record.setStudentId(candidate.studentId());
            record.setSourceMaterialId(candidate.sourceMaterialId());
            record.setSourceItemId(candidate.sourceItemId());
            record.setSuggestedTitle(candidate.suggestedTitle());
            record.setSuggestedDescription(candidate.suggestedDescription());
            record.setStatus(candidate.status().name());
            record.setResolvedExtNodeId(candidate.resolvedExtNodeId());
            records.add(record);
        }
        for (int start = 0; start < records.size(); start += BATCH_SIZE) {
            int end = Math.min(start + BATCH_SIZE, records.size());
            conceptCandidateMapper.insertBatch(records.subList(start, end));
        }
    }

    @Override
    public List<ConceptCandidate> findPendingByEnrollmentId(long enrollmentId) {
        List<ConceptCandidateRecord> records = conceptCandidateMapper.findPendingByEnrollmentId(enrollmentId);
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        return records.stream().map(MyBatisConceptCandidateRepositoryAdapter::toDomain).toList();
    }

    @Override
    public Optional<ConceptCandidate> findByIdForUpdate(long enrollmentId, long candidateId) {
        ConceptCandidateRecord record = conceptCandidateMapper.findByIdForUpdate(enrollmentId, candidateId);
        return record == null ? Optional.empty() : Optional.of(toDomain(record));
    }

    @Override
    public boolean markConfirmed(long candidateId, long resolvedExtNodeId) {
        return conceptCandidateMapper.markConfirmed(candidateId, resolvedExtNodeId) > 0;
    }

    @Override
    public boolean markIgnored(long candidateId) {
        return conceptCandidateMapper.markIgnored(candidateId) > 0;
    }

    private static ConceptCandidate toDomain(ConceptCandidateRecord record) {
        return new ConceptCandidate(
                record.getCandidateId(),
                record.getEnrollmentId(),
                record.getStudentId(),
                record.getSourceMaterialId(),
                record.getSourceItemId(),
                record.getSuggestedTitle(),
                record.getSuggestedDescription(),
                ConceptCandidateStatus.valueOf(record.getStatus()),
                record.getResolvedExtNodeId(),
                record.getCreatedAt(),
                record.getUpdatedAt()
        );
    }
}
