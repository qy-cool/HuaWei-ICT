/**
 * B1 编码模型统一出口：按项目保存上游策略与密文密钥，向编码任务签发短时租约，
 * 并由中控代理 OpenAI 兼容的 Chat Completions（含流式）。决策见
 * {@code .agents/notes/implemented/architecture/2026-12-01-coding-model-gateway.md}。
 */
package cloide.server.module.gateway;
