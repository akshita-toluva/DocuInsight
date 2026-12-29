# DocuInsight

**AI document assistant with grounded answers.** Upload a PDF, Word, text, CSV or image file — DocuInsight extracts the text, generates an AI report (Executive Summary, Technical Analysis or Custom), and answers questions about the document **with the page each answer came from**. If the answer is not in the document, it says so instead of making one up.

> **Live demo:** https://docu-insight-omega.vercel.app — free tier: the backend sleeps when idle, so the first request can take **1–2 minutes**. Heavy extraction can exceed the free 512 MB server (see [Limits](#known-limits)); the full app runs locally with Docker Compose.

---

## Features

| | |
|---|---|
| **Auth** | Register / log in, BCrypt passwords, stateless JWT on every request |
| **Upload & extract** | PDF (page by page), DOCX, TXT, CSV, images; scanned / image-only pages read by a vision model |
| **AI reports** | Executive Summary, Technical Analysis, Custom prompt; cached per file + type |
| **Ask the document (RAG)** | Answers cite numbered passages; sources show page + snippet; refuses when the document has no answer |
| **Compare** | One report across several documents |
| **Export** | Download any report as PDF or Word |
| **Fair use** | Per-user daily limits (5 reports, 30 questions) → HTTP 429 + `Retry-After`; remaining usage shown in the UI |
| **API docs** | Swagger UI with a JWT "Authorize" button (`/swagger-ui.html`) |

## How it works

Documents are split into 800-character chunks (page numbers kept), embedded locally with all-MiniLM-L6-v2, and stored in PostgreSQL + pgvector. 
For each question, the user's file is searched two ways — by **meaning** (pgvector) and by **exact words** (PostgreSQL full-text) — and the two ranked lists are merged ([Hybrid search](#hybrid-search)). The best chunks go to the LLM, which must cite them or say the answer isn't in the document.
Both searches filter on `fileId` and `userId`, so users can only ever retrieve their own documents.

## Hybrid search

Vector search finds what a chunk is *about*, but it is weak on exact values: a DOI, an ID like `INV-2024-0042` or a number such as `299` carries little meaning for an embedding model. Full-text search finds exact words but misses paraphrases. DocuInsight runs both and merges them.

1. **Vector branch** — top 20 chunks by cosine similarity (pgvector, HNSW).
2. **Keyword branch** — top 20 chunks matching the question's words, using a stored `tsvector` column (`'simple'` config) with a GIN index, ranked by PostgreSQL's `ts_rank_cd`. *`ts_rank_cd` scores word frequency and proximity — it is **not** BM25.*
3. **Reciprocal Rank Fusion** — each chunk scores `Σ 1 / (60 + rank)` over the branches that found it; the top 8 go to the LLM.

Two details that came from testing:
- **Common words are dropped** from the keyword query: a word in more than 30% of a file's chunks (e.g. "image" in an image-classification paper, found in 73% of chunks) made almost every chunk a "found by both" hit and pushed the real answer out. Words containing digits are always kept.
- **Security:** the `fileId` + `userId` filter is applied inside **both** branches. A Testcontainers test (real pgvector database) proves a user can never retrieve another user's chunks — and was checked by removing the filter, which makes it fail.

Switch with `RETRIEVAL_MODE=vector|hybrid` (default `hybrid`).

## Quality — measured, not assumed

A 38-question evaluation on one 12-page research paper: facts, multi-part, paraphrases, questions **not** in the document, summaries, and 8 questions targeting exact values (DOIs, an arXiv ID, page numbers, class codes). Both runs used the same 38 questions sent to the Q&A API on the same day; only `RETRIEVAL_MODE` changed:

| | Vector | Hybrid |
|---|---|---|
| Correct | 23 / 38 | **34 / 38** |
| Exact-value questions | 3 / 8 | **7 / 8** |
| Answer exists but refused | 14 | **2** |
| Correct source page cited | 17 / 32 | **30 / 32** |
| Made-up answers | 0 | **0** |
| Must-refuse questions refused | 6 / 6 | **6 / 6** |

No question that passed with vector search failed with hybrid. Still failing: summary questions (retrieval sends 8 chunks, a summary needs the whole document), one paraphrase with no shared words ("Which network performed **worst**?"), and two answers marked wrong by the keyword scorer or an ambiguous question.

*Limits of this test:* one document, 38 questions, one run each; answers are scored by keyword matching. It shows the mechanism works and catches regressions — it is not a general accuracy figure.

## Engineering decisions

| Decision | Why | Trade-off |
|---|---|---|
| **RRF** to merge vector + keyword results | Uses only ranks, so cosine scores (0–1) and `ts_rank_cd` scores (unbounded) never need to be put on the same scale; no weights to tune | A chunk found by both lists always beats one found by only one — which is why common words had to be filtered |
| **No cross-encoder reranker** | A reranker model would need several hundred MB more RAM; the backend already runs at ~430–470 MiB on a 512 MB server | Ranking is a bit less precise than with a reranker |
| **`'simple'` text-search config** (not `'english'`) | No stemming and no stop-word removal, so IDs, codes and numbers stay exact (`INV-2024-0042`, `B7`) | No stemming: "image" ≠ "images" — handled by also searching the singular/plural form of letter-only words |
| **Drop words in > 30% of a file's chunks** | Common words can't tell chunks apart but flood the keyword list (measured: "image" in 73% of chunks hid the answer) | A question made only of common words falls back to vector-only behaviour |
| **Filter `fileId` + `userId` in both branches** | Each branch is a separate query; filtering only one would leak other users' text through the other | Tested with Testcontainers, including a deliberate-failure check |
| **Generated `tsvector` column + GIN index, created at startup** | Always in sync with `content` without code changes; `IF NOT EXISTS` makes it safe on every restart and on Neon | No migration tool (Flyway) — acceptable for one additive change |

## Tech stack

| Layer | Technology |
|---|---|
| Backend | Java 21, Spring Boot 4.1.1, Spring Security + JWT (jjwt 0.12), Spring AI 2.0.1 |
| Database | PostgreSQL + pgvector (HNSW index, cosine distance), Hibernate |
| LLM | Groq — `openai/gpt-oss-120b` (reports, Q&A), `qwen/qwen3.8-27b` (vision) |
| Embeddings | all-MiniLM-L6-v2 run locally with ONNX Runtime + HuggingFace tokenizer (no external embedding API) |
| Documents | PDFBox 3.0.7, Apache POI 5.3, OpenCSV 5.9, openhtmltopdf (PDF export) |
| Frontend | React 19, Vite, React Router, Axios |
| DevOps | Docker (multi-stage, non-root), Docker Compose, Swagger / springdoc |
| Hosting (free) | Vercel (frontend), Render (backend container), Neon (Postgres + pgvector) |

## Run locally

**Prerequisites:** Docker Desktop, Node 20+, a free [Groq API key](https://console.groq.com), and the model files `model.onnx` + `tokenizer.json` from [sentence-transformers/all-MiniLM-L6-v2](https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2) in a local folder.

1. Create a `.env` file in the project root (git-ignored):
   ```
   DB_PASSWORD=choose-a-password
   JWT_SECRET=a-long-random-base64-string
   GROQ_API_KEY=your-groq-key
   ```
2. Build and start backend + database:
   ```
   docker build --build-context models=<path-to-model-folder> -t docuinsight-backend .
   docker compose up -d
   ```
   Without `--build-context`, the image downloads the model files from Hugging Face during the build.
3. Start the frontend:
   ```
   cd frontend
   npm install
   npm run dev
   ```
4. Open http://localhost:5173 — API docs at http://localhost:8080/swagger-ui.html

### Configuration (environment variables)

| Variable | Required | Default |
|---|---|---|
| `DB_URL` | no | `jdbc:postgresql://localhost:5433/docuInsight_db` |
| `DB_USERNAME` / `DB_PASSWORD` | password yes | `postgres` |
| `JWT_SECRET` | **yes** | — |
| `GROQ_API_KEY` | **yes** | — |
| `CORS_ALLOWED_ORIGINS` | no | `http://localhost:5173` |
| `EMBEDDING_MODEL_DIR` | no | local model folder |
| `REPORTS_PER_DAY` / `QUESTIONS_PER_DAY` | no | `5` / `30` |
| `RETRIEVAL_MODE` | no | `hybrid` (`vector` = meaning-only search) |
| `PORT` | no | `8080` |

Secrets have no defaults: the app refuses to start if one is missing.

## API overview

| Area | Endpoints |
|---|---|
| Auth | `POST /api/auth/register`, `POST /api/auth/login` |
| Files | `POST /api/files/upload`, `GET /api/files/my-files`, `POST /api/files/{fileId}/extract` |
| Reports | `POST /api/reports/generate/{fileId}`, `GET /api/reports/my-reports`, `GET /api/reports/{reportId}`, `GET /api/reports/file/{fileId}`, `DELETE /api/reports/{reportId}`, `GET /api/reports/{reportId}/export` |
| Q&A | `POST /api/reports/{reportId}/ask` |
| Compare | `POST /api/multi-reports/generate`, `GET /api/multi-reports/...` |
| User | `GET/PUT /api/users/profile`, `PUT /api/users/changePassword`, `GET /api/users/usage` |

Full, interactive list: `/swagger-ui.html`.

## Known limits

- **Memory:** the backend (Spring + local embedding model) uses about **430–470 MiB**; Render's free tier allows 512 MB, so heavy extraction can be killed there. Tuned with a fixed heap, SerialGC, C1-only JIT, capped metaspace/code cache, ONNX arena off, and embedding in batches of 8.
- **Cold start:** the free backend sleeps after 15 minutes; waking takes ~1–2 minutes on 0.1 CPU.
- **LLM quota:** one shared free Groq key ≈ 8K tokens/minute — roughly one report per minute across all users. Vision is limited to 5 text-poor pages per file; failed image calls are skipped, not fatal.
- **Uploads** are stored on the container disk (not persistent on the free tier); extracted text lives in the database.
- **Ranking:** hybrid search fixes most exact-value misses, but summary questions and paraphrases that share no words with the document can still be refused.
- **Reports** on very large documents use the first 30,000 characters.

## Scaling roadmap

1. **Queue AI work** — reports and ingestion as background jobs (status `PENDING` → UI polls), so provider limits become waiting time instead of errors.
2. **Global daily budget** next to per-user limits; **plans** (free / paid) mapped to quotas — the paid tier pays for a paid LLM tier on the same org key.
3. **Object storage** (S3 / R2) for uploads → stateless servers → several instances behind a load balancer (JWT is already stateless).
4. **Reports built from retrieved chunks** instead of the first 30k characters, and **pre-computed section summaries** for summary questions.
5. **Load testing** (k6) and monitoring to find the next bottleneck.

## Project structure

```
src/main/java/com/docuinsight/docuinsight/
  config/       OpenAPI (Swagger) setup
  controller/   REST controllers + global exception handler
  embedding/    Local ONNX embedding model, self-check
  model/        Entities and DTOs
  security/     JWT filter, Spring Security config, CORS
  service/      Extraction, chunking, ingestion, retrieval, LLM, reports, quotas
frontend/src/   React pages, components, API client
Dockerfile, docker-compose.yml
```