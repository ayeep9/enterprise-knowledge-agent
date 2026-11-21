package com.rag.agent.toolkit.invoke;

import com.rag.agent.toolkit.error.ToolErrorType;
import com.rag.agent.toolkit.error.ToolExecutionException;
import com.rag.agent.toolkit.registry.ToolDescriptor;
import com.rag.common.entity.DocEntity;
import com.rag.common.entity.DocPermissionEntity;
import com.rag.common.repository.DocPermissionRepository;
import com.rag.common.repository.DocumentRepository;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 工具权限判定 ToolPermissionEvaluator（P11）
 * ----------------------------------------------------------------------------
 * 复用项目现有权限体系，不新建权限模型：
 *   1. 注解白名单 {@code @RagTool(allowedUsers=...)}（可由 Nacos
 *      ai.agent.toolkit.tools.&lt;name&gt;.allowed-users 追加）；
 *   2. 业务权限标识：{@code doc:read} → 查 doc_permission 表（上传时 owner 隐式授权）
 *      与 documents.owner_id，判定当前用户是否可见入参 docId；
 *   3. 未知权限标识按失败关闭（拒绝），避免拼写错误导致越权。
 *
 * 当前用户来自 {@code UserContext}（与 UserContextFilter 同一契约）。
 * ============================================================================
 */
public class ToolPermissionEvaluator {

    private final DocumentRepository documents;

    private final DocPermissionRepository permissions;

    /**
     * 构造判定器。
     *
     * @param documents   文档仓库（可空：无 JPA 环境下 doc:read 一律拒绝）
     * @param permissions 文档权限仓库（可空）
     */
    public ToolPermissionEvaluator(DocumentRepository documents, DocPermissionRepository permissions) {
        this.documents = documents;
        this.permissions = permissions;
    }

    /**
     * 校验用户是否有权调用工具。
     *
     * @param descriptor 工具
     * @param user       当前用户
     * @param args       入参
     * @throws ToolExecutionException 无权限（FORBIDDEN）
     */
    public void check(ToolDescriptor descriptor, String user, Map<String, Object> args) {
        check(descriptor, List.of(), user, args);
    }

    /**
     * 校验用户是否有权调用工具（额外白名单来自 Nacos）。
     *
     * @param descriptor       工具
     * @param extraAllowed     运行期白名单（Nacos ai.agent.toolkit.tools.&lt;name&gt;.allowed-users）
     * @param user             当前用户
     * @param args             入参
     * @throws ToolExecutionException 无权限（FORBIDDEN）
     */
    public void check(ToolDescriptor descriptor, List<String> extraAllowed, String user,
                      Map<String, Object> args) {
        List<String> allowed = effectiveAllowedUsers(descriptor, extraAllowed);
        if (!allowed.isEmpty() && allowed.stream().noneMatch(u -> u.equalsIgnoreCase(user))) {
            throw forbidden(descriptor, "工具 " + descriptor.name() + " 仅限白名单用户调用");
        }
        String permission = descriptor.permission();
        if (permission == null || permission.isBlank()) {
            return;
        }
        if ("doc:read".equalsIgnoreCase(permission.trim())) {
            checkDocRead(descriptor, user, args);
            return;
        }
        throw forbidden(descriptor, "未知权限标识 " + permission + "，按失败关闭处理");
    }

    /**
     * 合并注解白名单与运行期白名单（Nacos 追加，不覆盖注解）。
     *
     * @param descriptor   工具
     * @param extraAllowed 运行期白名单
     * @return 合并后的白名单（去重、去空白）
     */
    private List<String> effectiveAllowedUsers(ToolDescriptor descriptor, List<String> extraAllowed) {
        List<String> merged = new ArrayList<>(descriptor.allowedUsers());
        if (extraAllowed != null) {
            for (String u : extraAllowed) {
                if (u != null && !u.isBlank() && merged.stream().noneMatch(x -> x.equalsIgnoreCase(u.trim()))) {
                    merged.add(u.trim());
                }
            }
        }
        return merged;
    }

    /**
     * doc:read 判定：doc_permission 授权 或 文档 owner。
     *
     * @param descriptor 工具
     * @param user       当前用户
     * @param args       入参
     */
    private void checkDocRead(ToolDescriptor descriptor, String user, Map<String, Object> args) {
        Object raw = args.get("docId");
        if (raw == null) {
            // 列表/聚合类工具：由工具自身按权限过滤结果
            return;
        }
        Long docId;
        try {
            docId = Long.parseLong(String.valueOf(raw));
        } catch (NumberFormatException ex) {
            throw new ToolExecutionException(descriptor.name(), ToolErrorType.INVALID_ARGUMENT,
                    "参数 docId 必须是数字");
        }
        if (permissions != null) {
            boolean granted = permissions.findByUserId(user).stream()
                    .map(DocPermissionEntity::getDocId)
                    .anyMatch(docId::equals);
            if (granted) {
                return;
            }
        }
        if (documents != null) {
            DocEntity doc = documents.findById(docId).orElse(null);
            if (doc != null && user.equalsIgnoreCase(doc.getOwnerId())) {
                return;
            }
        }
        throw forbidden(descriptor, "无权访问文档 " + docId + "（doc_permission 未授权且非 owner）");
    }

    /**
     * 构造无权限异常。
     *
     * @param descriptor 工具
     * @param message    提示
     * @return 标准异常
     */
    private ToolExecutionException forbidden(ToolDescriptor descriptor, String message) {
        return new ToolExecutionException(descriptor.name(), ToolErrorType.FORBIDDEN, message);
    }
}
