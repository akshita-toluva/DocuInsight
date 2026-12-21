package com.docuinsight.docuinsight.search;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers
class HybridSearchSecurityTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    private static HybridSearchRepository repository;

    @BeforeAll
    static void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS vector");
        jdbc.execute("""
                CREATE TABLE vector_store (
                    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
                    content text,
                    metadata json,
                    embedding vector(384))
                """);
        new HybridSearchSchema(jdbc, null).run(null);

        insert(jdbc, "10", "1", "User A notes about the quarterly budget.");
        insert(jdbc, "10", "2", "Secret of user B: account code ZEBRA7781.");
        insert(jdbc, "20", "2", "User B contract ZEBRA7781 signed.");

        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embed(anyString())).thenReturn(vector());
        repository = new HybridSearchRepository(new NamedParameterJdbcTemplate(ds), embeddingModel);
    }

    @Test
    void userCannotSeeAnotherUsersChunkInSameFile() {
        List<Document> results = repository.search(10, 1, "ZEBRA7781", 20, 20, 0.25);

        assertThat(results).isNotEmpty();
        assertThat(results).allSatisfy(d -> assertThat(d.getMetadata().get("userId")).isEqualTo("1"));
        assertThat(results).noneMatch(d -> d.getText().contains("ZEBRA7781"));
    }

    @Test
    void userCannotSearchAnotherUsersFile() {
        List<Document> results = repository.search(20, 1, "ZEBRA7781", 20, 20, 0.25);

        assertThat(results).isEmpty();
    }

    @Test
    void ownerFindsOwnChunkThroughKeywordSearch() {
        List<Document> results = repository.search(20, 2, "ZEBRA7781", 20, 20, 0.25);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getText()).contains("ZEBRA7781");
        assertThat(results.get(0).getMetadata()).containsKey("kwRank");
    }

    private static void insert(JdbcTemplate jdbc, String fileId, String userId, String content) {
        jdbc.update("INSERT INTO vector_store (content, metadata, embedding) VALUES (?, CAST(? AS json), CAST(? AS vector))",
                content,
                "{\"fileId\":\"" + fileId + "\",\"userId\":\"" + userId + "\",\"chunkIndex\":0}",
                vectorLiteral());
    }

    private static float[] vector() {
        float[] v = new float[384];
        v[0] = 1f;
        return v;
    }

    private static String vectorLiteral() {
        StringBuilder sb = new StringBuilder("[1");
        for (int i = 1; i < 384; i++) {
            sb.append(",0");
        }
        return sb.append(']').toString();
    }
}