package com.docuinsight.docuinsight.search;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hybrid retrieval: pgvector similarity (meaning) + PostgreSQL full-text search (exact words),
 * merged with Reciprocal Rank Fusion: score = sum over branches of 1 / (RRF_K + rank).
 * Keyword ranking uses ts_rank_cd (term frequency + proximity) - it is NOT BM25.
 * SECURITY: the fileId + userId filter is applied inside BOTH branches.
 */
@Repository
public class HybridSearchRepository {

    static final int RRF_K = 60;
    private static final int MAX_TERMS = 16;
    private static final double MAX_DOC_FREQ = 0.30;
    private static final Logger log = LoggerFactory.getLogger(HybridSearchRepository.class);
    private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N}._-]*");
    private static final Set<String> STOPWORDS = Set.of(
            "a", "an", "the", "and", "or", "of", "in", "on", "at", "to", "for", "from", "by", "with", "as",
            "is", "are", "was", "were", "be", "been", "do", "does", "did", "it", "its", "this", "that",
            "these", "those", "what", "which", "who", "whom", "how", "when", "where", "why", "about",
            "me", "you", "can", "please", "tell", "give", "list", "there", "any", "document");

    private final NamedParameterJdbcTemplate jdbc;
    private final EmbeddingModel embeddingModel;
    private final ObjectMapper json = new ObjectMapper();

    public HybridSearchRepository(NamedParameterJdbcTemplate jdbc, EmbeddingModel embeddingModel) {
        this.jdbc = jdbc;
        this.embeddingModel = embeddingModel;
    }

    public List<Document> search(long fileId, long userId, String query,
                                 int candidates, int topK, double minSimilarity) {
        List<String> terms = keywordTerms(query);
        terms = dropCommonTerms(fileId, userId, terms);

        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("qvec", toVectorLiteral(embeddingModel.embed(query)))
                .addValue("fileId", Long.toString(fileId))
                .addValue("userId", Long.toString(userId))
                .addValue("minSim", minSimilarity)
                .addValue("n", candidates)
                .addValue("k", RRF_K)
                .addValue("topK", topK);

        // OR of the important words: a chunk matching more of them ranks higher (ts_rank_cd)
        String tsquery = "NULL::tsquery";   // no usable words -> keyword branch returns nothing
        if (!terms.isEmpty()) {
            StringJoiner or = new StringJoiner(" || ");
            for (int i = 0; i < terms.size(); i++) {
                or.add("plainto_tsquery('simple', :t" + i + ")");   // bound parameter: no SQL injection
                p.addValue("t" + i, terms.get(i));
            }
            tsquery = or.toString();
        }

        String sql = """
                WITH vec AS (
                    SELECT id, row_number() OVER (ORDER BY embedding <=> CAST(:qvec AS vector)) AS rnk
                    FROM vector_store
                    WHERE metadata->>'fileId' = :fileId AND metadata->>'userId' = :userId
                      AND 1 - (embedding <=> CAST(:qvec AS vector)) >= :minSim
                    ORDER BY embedding <=> CAST(:qvec AS vector)
                    LIMIT :n
                ),
                kw AS (
                    SELECT id, row_number() OVER (ORDER BY ts_rank_cd(content_tsv, q.query) DESC) AS rnk
                    FROM vector_store, (SELECT %s AS query) q
                    WHERE metadata->>'fileId' = :fileId AND metadata->>'userId' = :userId
                      AND content_tsv @@ q.query
                    ORDER BY ts_rank_cd(content_tsv, q.query) DESC
                    LIMIT :n
                ),
                fused AS (
                    SELECT id,
                           SUM(1.0 / (:k + rnk))                     AS rrf,
                           MAX(CASE WHEN src = 'v' THEN rnk END)     AS vec_rank,
                           MAX(CASE WHEN src = 'k' THEN rnk END)     AS kw_rank
                    FROM (SELECT id, rnk, 'v' AS src FROM vec
                          UNION ALL
                          SELECT id, rnk, 'k' AS src FROM kw) ranked
                    GROUP BY id
                )
                SELECT v.id::text AS id, v.content, v.metadata::text AS metadata,
                       f.rrf, f.vec_rank, f.kw_rank
                FROM fused f
                JOIN vector_store v ON v.id = f.id
                ORDER BY f.rrf DESC
                LIMIT :topK
                """.formatted(tsquery);

        return jdbc.query(sql, p, (rs, row) -> {
            Map<String, Object> metadata = parseMetadata(rs.getString("metadata"));
            // Spring AI forbids null metadata values: only record the branches that found this chunk
            Object vecRank = rs.getObject("vec_rank");
            Object kwRank = rs.getObject("kw_rank");
            if (vecRank != null) {
                metadata.put("vecRank", vecRank);
            }
            if (kwRank != null) {
                metadata.put("kwRank", kwRank);
            }
            return Document.builder()
                    .id(rs.getString("id"))
                    .text(rs.getString("content"))
                    .metadata(metadata)
                    .score(rs.getDouble("rrf"))
                    .build();
        });
    }

    private List<String> dropCommonTerms(long fileId, long userId, List<String> terms) {
        if (terms.isEmpty()) {
            return terms;
        }
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("fileId", Long.toString(fileId))
                .addValue("userId", Long.toString(userId));
        StringJoiner cols = new StringJoiner(", ");
        for (int i = 0; i < terms.size(); i++) {
            cols.add("count(*) FILTER (WHERE content_tsv @@ plainto_tsquery('simple', :t" + i + ")) AS df" + i);
            p.addValue("t" + i, terms.get(i));
        }
        String sql = "SELECT count(*) AS total, " + cols + " FROM vector_store"
                + " WHERE metadata->>'fileId' = :fileId AND metadata->>'userId' = :userId";
        Map<String, Object> row = jdbc.queryForMap(sql, p);
        long total = ((Number) row.get("total")).longValue();
        if (total == 0) {
            return terms;
        }
        List<String> kept = new ArrayList<>();
        List<String> dropped = new ArrayList<>();
        for (int i = 0; i < terms.size(); i++) {
            String t = terms.get(i);
            long df = ((Number) row.get("df" + i)).longValue();
            if (t.chars().anyMatch(Character::isDigit) || df <= MAX_DOC_FREQ * total) {
                kept.add(t);
            } else {
                dropped.add(t);
            }
        }
        log.info("File ID={} keyword terms {} (dropped as too common: {})", fileId, kept, dropped);
        return kept;
    }

    // Lower-case words, stopwords removed, duplicates removed, at most MAX_TERMS
    static List<String> keywordTerms(String query) {
        LinkedHashSet<String> terms = new LinkedHashSet<>();
        Matcher m = TOKEN.matcher(query == null ? "" : query.toLowerCase(Locale.ROOT));
        while (m.find() && terms.size() < MAX_TERMS) {
            String t = m.group();
            if (!STOPWORDS.contains(t)) {
                terms.add(t);
                // 'simple' has no stemming: also match the singular/plural form (image <-> images).
                // Letters only, so codes and numbers (INV-2024-0042, 299, b7) stay exact.
                if (t.length() > 3 && t.chars().allMatch(Character::isLetter)) {
                    terms.add(t.endsWith("s") ? t.substring(0, t.length() - 1) : t + "s");
                }
            }
        }
        return new ArrayList<>(terms);
    }

    private static String toVectorLiteral(float[] v) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < v.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(v[i]);
        }
        return sb.append(']').toString();
    }

    private Map<String, Object> parseMetadata(String text) {
        try {
            Map<String, Object> m = json.readValue(text, new TypeReference<Map<String, Object>>() {});
            return new HashMap<>(m);
        } catch (Exception e) {
            return new HashMap<>();
        }
    }
}