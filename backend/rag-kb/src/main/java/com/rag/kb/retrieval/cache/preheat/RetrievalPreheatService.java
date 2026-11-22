package com.rag.kb.retrieval.cache.preheat;

import com.rag.common.repository.DocumentRepository;
import com.rag.kb.config.RetrievalCacheProperties;
import com.rag.kb.retrieval.cache.metric.RetrievalCacheMetrics;
import com.rag.kb.retrieval.cache.store.CacheStringStore;
import com.rag.rag.retrieve.HybridChunk;
import com.rag.rag.retrieve.HybridRetriever;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.task.AsyncTaskExecutor;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ============================================================================
 * 检索缓存预热服务 RetrievalPreheatService（P20 门禁④）
 * ----------------------------------------------------------------------------
 * 场景：知识库上线/大版本导入后，第一批用户问句必然全部穿透（冷启动抖动）。
 * 预热任务在后台用「该空间全部未删文档」作为可见集跑一遍真实检索，
 * 走正常装饰器路径写入 L1+L2，用户随后命中。
 *
 * 状态存储（硬约束 7：不新增业务表）：Redis 字符串 key
 *   {prefix}preheat:task:{taskId}  →  "state|total|done|ok|fail|startedAt|finishedAt|reason"
 * 查询接口读同一 key，进程重启后仍可查（TTL 1 小时）。
 *
 * 线程：优先复用 Spring 的 AsyncTaskExecutor；不可用时退化为 2 线程 daemon 池
 * （不占用业务线程，任务数受 preheat-max-queries 限制，不会出现池膨胀）。
 * ============================================================================
 */
@Slf4j
public class RetrievalPreheatService {

    /** 任务状态 key 前缀段。 */
    private static final String TASK_KEY = "preheat:task:";

    /** 任务状态保留秒数。 */
    private static final long TASK_TTL_SECONDS = 3600L;

    private final RetrievalCacheProperties properties;

    private final HybridRetriever hybridRetriever;

    private final DocumentRepository documentRepository;

    private final CacheStringStore store;

    private final AsyncTaskExecutor taskExecutor;

    private final ExecutorService fallbackExecutor;

    /** 指标（可空：单测 5 参构造不注入）。 */
    private final RetrievalCacheMetrics metrics;

    /**
     * 构造注入。
     *
     * @param properties         缓存配置
     * @param hybridRetriever    真实混合检索（调用即经切面写缓存）
     * @param documentRepository 文档仓库（空间可见集）
     * @param store              状态存储（复用 L2 的字符串存储抽象）
     * @param executors          Spring 异步执行器（可缺省）
     */
    public RetrievalPreheatService(RetrievalCacheProperties properties,
                                   HybridRetriever hybridRetriever,
                                   DocumentRepository documentRepository,
                                   CacheStringStore store,
                                   ObjectProvider<AsyncTaskExecutor> executors) {
        this(properties, hybridRetriever, documentRepository, store, null, executors);
    }

    /**
     * 构造注入（生产路径，带指标埋点）。
     *
     * @param properties         缓存配置
     * @param hybridRetriever    真实混合检索（调用即经切面写缓存）
     * @param documentRepository 文档仓库（空间可见集）
     * @param store              状态存储（复用 L2 的字符串存储抽象）
     * @param metrics            指标（可空）
     * @param executors          Spring 异步执行器（可缺省）
     */
    public RetrievalPreheatService(RetrievalCacheProperties properties,
                                   HybridRetriever hybridRetriever,
                                   DocumentRepository documentRepository,
                                   CacheStringStore store,
                                   RetrievalCacheMetrics metrics,
                                   ObjectProvider<AsyncTaskExecutor> executors) {
        this.properties = properties;
        this.hybridRetriever = hybridRetriever;
        this.documentRepository = documentRepository;
        this.store = store;
        this.metrics = metrics;
        this.taskExecutor = executors.getIfAvailable();
        this.fallbackExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "cache-preheat");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 提交预热任务（异步执行，立即返回任务快照）。
     *
     * @param kbId    知识库空间 ID
     * @param queries 待预热问句列表
     * @return 任务快照（初始 RUNNING/QUEUED）
     */
    public PreheatTask submit(String kbId, List<String> queries) {
        if (!properties.isEnabled() || !properties.isPreheatEnabled()) {
            throw new IllegalStateException("检索缓存或预热能力已关闭（ai.kb.retrieval.cache.enabled / preheat-enabled）");
        }
        if (kbId == null || kbId.isBlank()) {
            throw new IllegalArgumentException("kbId 不能为空");
        }
        List<String> cleaned = new ArrayList<>();
        if (queries != null) {
            for (String q : queries) {
                if (q != null && !q.isBlank() && !cleaned.contains(q.trim())) {
                    cleaned.add(q.trim());
                }
            }
        }
        int max = properties.effectivePreheatMaxQueries();
        if (cleaned.isEmpty()) {
            throw new IllegalArgumentException("queries 不能为空");
        }
        if (cleaned.size() > max) {
            throw new IllegalArgumentException("单次预热最多 " + max + " 条 query（当前 " + cleaned.size() + "）");
        }
        Set<Long> visible = new LinkedHashSet<>(documentRepository.findDocIdsByKbIdAndDeletedAtIsNull(kbId));
        if (visible.isEmpty()) {
            throw new IllegalStateException("空间 " + kbId + " 内没有未删除文档，无需预热");
        }
        String taskId = "ph-" + UUID.randomUUID().toString().substring(0, 8);
        PreheatTask task = new PreheatTask(taskId, kbId, cleaned.size(), 0, 0, 0,
                "RUNNING", System.currentTimeMillis(), 0L, visible.size(), null);
        save(task);
        log.info("[RetrievalCache] 预热任务提交 taskId={} kbId={} queries={} visibleDocs={}",
                taskId, kbId, cleaned.size(), visible.size());
        Runnable job = () -> run(task, cleaned, visible);
        if (taskExecutor != null) {
            taskExecutor.execute(job);
        } else {
            fallbackExecutor.execute(job);
        }
        return task;
    }

    /**
     * 查询任务状态。
     *
     * @param taskId 任务 ID
     * @return 快照
     */
    public Optional<PreheatTask> status(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        try {
            PreheatTask parsed = parse(store.get(taskKey(taskId)));
            if (parsed == null) {
                return Optional.empty();
            }
            // 状态串里不存 taskId（key 已含），返回时回填便于调用方回显
            return Optional.of(new PreheatTask(taskId, parsed.kbId(), parsed.total(), parsed.done(),
                    parsed.ok(), parsed.fail(), parsed.state(), parsed.startedAt(), parsed.finishedAt(),
                    parsed.visibleDocs(), parsed.reason()));
        } catch (Exception e) {
            log.warn("[RetrievalCache] 预热任务状态读取失败 taskId={}: {}", taskId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 执行预热（逐 query 调用真实检索，命中/写缓存由装饰器负责）。
     *
     * @param initial   初始任务
     * @param queries   问句
     * @param visible   可见集
     */
    private void run(PreheatTask initial, List<String> queries, Set<Long> visible) {
        long deadline = initial.startedAt() + properties.effectivePreheatTimeoutSeconds() * 1000L;
        int done = 0;
        int ok = 0;
        int fail = 0;
        String state = "DONE";
        String reason = null;
        for (String q : queries) {
            if (System.currentTimeMillis() > deadline) {
                state = "FAILED";
                reason = "预热超时(" + properties.effectivePreheatTimeoutSeconds() + "s)，剩余 "
                        + (queries.size() - done) + " 条未执行";
                break;
            }
            try {
                List<HybridChunk> chunks = hybridRetriever.retrieve(q, visible);
                done++;
                if (chunks == null || chunks.isEmpty()) {
                    fail++;
                    onPreheatFailure();
                    log.warn("[RetrievalCache] 预热无命中 query={}（已计入失败）", q);
                } else {
                    ok++;
                    onPreheatSuccess();
                }
            } catch (Exception e) {
                done++;
                fail++;
                onPreheatFailure();
                log.warn("[RetrievalCache] 预热执行异常 query={} err={}", q, e.getMessage());
            }
            save(new PreheatTask(initial.taskId(), initial.kbId(), initial.total(), done, ok, fail,
                    "RUNNING", initial.startedAt(), 0L, initial.visibleDocs(), null));
        }
        PreheatTask finished = new PreheatTask(initial.taskId(), initial.kbId(), initial.total(),
                queries.size(), ok, fail, state, initial.startedAt(), System.currentTimeMillis(),
                initial.visibleDocs(), reason);
        save(finished);
        log.info("[RetrievalCache] 预热任务完成 taskId={} kbId={} total={} ok={} fail={} state={}",
                initial.taskId(), initial.kbId(), queries.size(), ok, fail, state);
    }

    /** 预热成功计数（指标可空）。 */
    private void onPreheatSuccess() {
        if (metrics != null) {
            metrics.onPreheatSuccess();
        }
    }

    /** 预热失败计数（指标可空）。 */
    private void onPreheatFailure() {
        if (metrics != null) {
            metrics.onPreheatFailure();
        }
    }

    /** 写入任务状态（失败只告警，不影响预热本身）。 */
    private void save(PreheatTask task) {
        try {
            store.set(taskKey(task.taskId()), encode(task), TASK_TTL_SECONDS);
        } catch (Exception e) {
            log.warn("[RetrievalCache] 预热任务状态写入失败 taskId={}: {}", task.taskId(), e.getMessage());
        }
    }

    /** 任务状态 key。 */
    private String taskKey(String taskId) {
        return properties.effectiveKeyPrefix() + TASK_KEY + taskId;
    }

    /** 紧凑编码（避免为状态引入序列化框架）。 */
    private String encode(PreheatTask t) {
        return String.join("|", t.state(), String.valueOf(t.total()), String.valueOf(t.done()),
                String.valueOf(t.ok()), String.valueOf(t.fail()), String.valueOf(t.startedAt()),
                String.valueOf(t.finishedAt()), String.valueOf(t.visibleDocs()),
                t.kbId() == null ? "" : t.kbId(), t.reason() == null ? "" : t.reason().replace('|', '/'));
    }

    /** 解码（字段缺失返回 null）。 */
    private PreheatTask parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String[] f = raw.split("\\|", -1);
        if (f.length < 10) {
            return null;
        }
        return new PreheatTask(null, f[8], Integer.parseInt(f[1]), Integer.parseInt(f[2]),
                Integer.parseInt(f[3]), Integer.parseInt(f[4]), f[0],
                Long.parseLong(f[5]), Long.parseLong(f[6]), Integer.parseInt(f[7]),
                f[9].isEmpty() ? null : f[9]);
    }

    /**
     * 预热任务快照。
     *
     * @param taskId      任务 ID（查询时由调用方回填）
     * @param kbId        空间 ID
     * @param total       总条数
     * @param done        已执行
     * @param ok          成功（有命中并写入缓存）
     * @param fail        失败（无命中/异常）
     * @param state       RUNNING / DONE / FAILED
     * @param startedAt   开始时间
     * @param finishedAt  结束时间（0=未结束）
     * @param visibleDocs 可见文档数
     * @param reason      失败原因
     */
    public record PreheatTask(String taskId, String kbId, int total, int done, int ok, int fail,
                              String state, long startedAt, long finishedAt, int visibleDocs,
                              String reason) {
    }
}
