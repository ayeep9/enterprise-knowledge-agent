#!/bin/sh
# =============================================================================
# 企业私有知识库 Agent —— MinIO 桶一次性初始化脚本（幂等）
# 设计依据：design-contract.md §2（MinIO 凭据 minioadmin/minioadmin，桶 rag-docs）
#
# 定位：本脚本【不是常驻服务】，不写入 docker-compose.yml；
#       在 rag-minio 容器健康后，用 minio/mc 镜像一次性运行。
#
# 执行方式（项目根目录下，PowerShell）：
#   docker run --rm --network rag-agent-net `
#     -v "${PWD}/init/minio/init.sh:/init.sh:ro" `
#     minio/mc:RELEASE.2025-08-13T08-35-41Z sh /init.sh
#
# mc 镜像 tag 核实日期：2026-10-14
# 来源：https://dl.min.io/client/mc/release/linux-amd64/ （最新 mc.RELEASE.2025-08-13T08-35-41Z）
# 幂等保证：mc mb --ignore-existing 桶已存在时跳过，不报错。
# =============================================================================
set -e

MC_ALIAS="raglocal"
MINIO_ENDPOINT="http://rag-minio:9000"
MINIO_USER="minioadmin"
MINIO_PASSWORD="minioadmin"
BUCKET="rag-docs"

echo "[init-minio] 配置 mc alias: ${MC_ALIAS} -> ${MINIO_ENDPOINT}"
mc alias set "${MC_ALIAS}" "${MINIO_ENDPOINT}" "${MINIO_USER}" "${MINIO_PASSWORD}"

echo "[init-minio] 确保桶存在: ${BUCKET}"
mc mb --ignore-existing "${MC_ALIAS}/${BUCKET}"

echo "[init-minio] 当前桶列表:"
mc ls "${MC_ALIAS}"

echo "[init-minio] 完成。"
