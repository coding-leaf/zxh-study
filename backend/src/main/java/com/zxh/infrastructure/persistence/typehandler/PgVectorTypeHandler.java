package com.zxh.infrastructure.persistence.typehandler;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedJdbcTypes;
import org.apache.ibatis.type.MappedTypes;
import org.postgresql.util.PGobject;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

@MappedTypes(float[].class)
@MappedJdbcTypes(value = JdbcType.OTHER, includeNullJdbcType = true)
public class PgVectorTypeHandler extends BaseTypeHandler<float[]> {

    public static final int EXPECTED_DIMENSION = 1024;

    @Override
    public void setParameter(PreparedStatement ps, int i, float[] parameter, JdbcType jdbcType) throws SQLException {
        if (parameter == null) {
            throw new IllegalArgumentException("pgvector embedding must not be null");
        }
        setNonNullParameter(ps, i, parameter, jdbcType);
    }

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, float[] parameter, JdbcType jdbcType) throws SQLException {
        String vectorLiteral = toVectorLiteral(parameter);
        PGobject pgObject = new PGobject();
        pgObject.setType("vector");
        pgObject.setValue(vectorLiteral);
        ps.setObject(i, pgObject);
    }

    @Override
    public float[] getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return parseVector(rs.getString(columnName));
    }

    @Override
    public float[] getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return parseVector(rs.getString(columnIndex));
    }

    @Override
    public float[] getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return parseVector(cs.getString(columnIndex));
    }

    public static String toVectorLiteral(float[] vector) {
        if (vector == null) {
            throw new IllegalArgumentException("pgvector embedding must not be null");
        }
        if (vector.length != EXPECTED_DIMENSION) {
            throw new IllegalArgumentException(
                    "pgvector embedding dimension must be " + EXPECTED_DIMENSION + ", got " + vector.length
            );
        }
        StringBuilder sb = new StringBuilder(EXPECTED_DIMENSION * 12);
        sb.append('[');
        for (int idx = 0; idx < vector.length; idx++) {
            float value = vector[idx];
            if (Float.isNaN(value) || Float.isInfinite(value)) {
                throw new IllegalArgumentException(
                        "pgvector embedding contains non-finite value at index " + idx + ": " + value
                );
            }
            if (idx > 0) {
                sb.append(',');
            }
            sb.append(value == 0.0f ? 0.0f : value);
        }
        sb.append(']');
        return sb.toString();
    }

    public static float[] parseVector(String raw) throws SQLException {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() < 2 || trimmed.charAt(0) != '[' || trimmed.charAt(trimmed.length() - 1) != ']') {
            throw new SQLException("Invalid pgvector literal format: " + trimmed);
        }
        String body = trimmed.substring(1, trimmed.length() - 1).trim();
        if (body.isEmpty()) {
            throw new SQLException("Empty pgvector literal; expected " + EXPECTED_DIMENSION + " dimensions");
        }
        String[] parts = body.split(",");
        if (parts.length != EXPECTED_DIMENSION) {
            throw new SQLException(
                    "Invalid pgvector dimension: expected " + EXPECTED_DIMENSION + ", got " + parts.length
            );
        }
        float[] vector = new float[EXPECTED_DIMENSION];
        for (int idx = 0; idx < EXPECTED_DIMENSION; idx++) {
            try {
                float value = Float.parseFloat(parts[idx].trim());
                if (Float.isNaN(value) || Float.isInfinite(value)) {
                    throw new SQLException("pgvector contains non-finite value at index " + idx);
                }
                vector[idx] = value;
            } catch (NumberFormatException ex) {
                throw new SQLException("Invalid float value in pgvector at index " + idx + ": " + parts[idx], ex);
            }
        }
        return vector;
    }
}
