package com.docuinsight.docuinsight.search;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Hybrid search (keyword branch): adds a full-text column + GIN index to Spring AI's vector_store table.
 * Runs at startup, after Spring AI has created vector_store. Safe to run every time (IF NOT EXISTS).
 */
@Component
public class HybridSearchSchema implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(HybridSearchSchema.class);

    private final JdbcTemplate jdbc;

    // VectorStore is injected only so Spring creates it (and its vector_store table) before this class runs
    public HybridSearchSchema(JdbcTemplate jdbc, VectorStore vectorStore) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        // 'simple' = no stemming, no stopword removal: codes like INV-2024-0042, numbers and names stay exact
        jdbc.execute("""
                ALTER TABLE vector_store
                ADD COLUMN IF NOT EXISTS content_tsv tsvector
                GENERATED ALWAYS AS (to_tsvector('simple', coalesce(content, ''))) STORED
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS vector_store_content_tsv_idx ON vector_store USING GIN (content_tsv)");
        log.info("Hybrid search: content_tsv column and GIN index ready");
    }
}