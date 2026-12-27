# 设置分级表

> 自动生成，请勿手改。来源：`SettingsKeys.all`（单一事实源）。
> 重新生成：`./gradlew :app:testDebugUnitTest --tests "*SettingsTableDocTest"`

共 **92** 键：**54** AUTO / **16** CONFIRM / **22** PROPOSE。

AUTO = 对话可直接改；CONFIRM = 先弹确认卡片；PROPOSE = 对话一律拒写，只能由用户在设置页改。

| 键 | 类型 | 分级 | 分组 | 说明 |
|---|---|---|---|---|
| `model` | string | auto | 模型与生成 | 当前对话模型 |
| `temperature` | double 0.0..2.0 | auto | 模型与生成 | 采样温度 |
| `max_tool_rounds` | int 0..50 | auto | 模型与生成 | 单次回复最大工具轮次（0=不限制） |
| `thinking_level` | enum AUTO\|OFF\|LOW\|MEDIUM\|HIGH\|MAX | auto | 模型与生成 | 思考强度 |
| `verbosity` | enum CONCISE\|NORMAL\|DETAILED | auto | 模型与生成 | 回复篇幅 |
| `stream_enabled` | bool | auto | 模型与生成 | 流式输出 |
| `auto_compress` | bool | auto | 模型与生成 | 上下文过长时自动压缩 |
| `context_window_tokens` | int 0..2000000 | auto | 模型与生成 | 模型上下文窗口 token 数（0=未指定，压缩阈值按 40000 字符计） |
| `fallback_model` | string | auto | 模型与生成 | 备用模型（空=不降级） |
| `image_model` | string | auto | 模型与生成 | 图像生成模型（空=禁用生成） |
| `video_model` | string | auto | 模型与生成 | 视频生成模型（空=禁用生成） |
| `quick_model` | string | auto | 分工模型 | 快捷功能模型（空=跟随对话模型） |
| `translate_model` | string | auto | 分工模型 | 翻译模型（空=跟随对话模型） |
| `ocr_model` | string | auto | 分工模型 | 文字识别模型（空=跟随对话模型） |
| `compress_model` | string | auto | 分工模型 | 上下文压缩模型（空=跟随对话模型） |
| `sub_agent_model` | string | auto | 分工模型 | 子代理模型（空=跟随对话模型） |
| `stt_model` | string | auto | 分工模型 | 语音转写模型 |
| `embedding_model` | string | auto | 分工模型 | 记忆向量模型（空=不启用向量检索） |
| `task_model_overrides` | json | auto | 分工模型 | 任务级模型覆盖（JSON 对象，key 取值 title/memory/summary/plan；空=跟随分工模型） |
| `auto_memory` | bool | auto | 记忆 | 对话后自动总结长期记忆 |
| `memory_top_k` | int 1..50 | auto | 记忆 | 每轮注入的记忆条数上限 |
| `memory_per_category_quota` | int 1..20 | auto | 记忆 | 每类记忆的注入配额 |
| `memory_budget_chars` | int 200..8000 | auto | 记忆 | 每轮注入记忆的字符预算 |
| `memory_category_order` | json | auto | 记忆 | 记忆分类排序（JSON 字符串数组） |
| `memory_triggers` | json | confirm | 记忆 | 记忆触发词表（JSON 对象） |
| `recall_presets` | json | confirm | 记忆 | 历史召回预设（JSON 数组） |
| `active_recall_preset` | string | auto | 记忆 | 当前激活的历史召回预设（传预设 id 或名称；空串=取消激活） |
| `sub_agent_enabled` | bool | confirm | 子代理 | 启用子代理（AI 可派子代理完成子任务） |
| `sub_agent_concurrency` | int 0..16 | auto | 子代理 | 子代理并发上限（0=不限） |
| `sub_agent_max_rounds` | int 0..50 | auto | 子代理 | 子代理单成员最大轮次（0=不限制） |
| `sub_agent_team_budget` | int 0..1000000 | confirm | 子代理 | 团队累计 token 预算 |
| `sub_agent_tools` | json | confirm | 子代理 | 子代理可用工具集（JSON 字符串数组） |
| `sub_agent_roles` | json | confirm | 子代理 | 子代理角色定义（JSON 数组） |
| `sidecar_enabled` | json | auto | 旁路能力 | 旁路能力开关（JSON 对象，key 取值 title/memory/summary/plan；缺 key=开启） |
| `sidecar_prompts` | json | confirm | 旁路能力 | 旁路提示词覆盖（JSON 对象，key 取值 title/memory/summary/plan；空白=内置默认） |
| `app_language` | enum SYSTEM\|ZH\|EN | auto | 外观 | 应用界面语言（需重启或刷新界面后完全生效） |
| `theme_mode` | enum SYSTEM\|LIGHT\|DARK | auto | 外观 | 主题模式 |
| `theme_palette` | enum PAPER\|GRAPHITE\|BAY\|MIST\|MOSS\|CUSTOM | auto | 外观 | 主题配色 |
| `custom_theme_palette` | json | auto | 外观 | 自定义配色（JSON 对象） |
| `dynamic_color` | bool | auto | 外观 | 跟随系统取色 |
| `amoled` | bool | auto | 外观 | 纯黑（AMOLED）背景 |
| `smooth_stream` | bool | auto | 外观 | 平滑流式输出 |
| `bubble_opacity` | double 0.6..1.0 | auto | 外观 | 消息气泡不透明度 |
| `chat_font_scale` | double 0.85..1.3 | auto | 外观 | 聊天区字号缩放 |
| `show_model_name` | bool | auto | 外观 | 消息上显示模型名 |
| `show_timestamp` | bool | auto | 外观 | 消息上显示时间 |
| `show_message_meta` | bool | auto | 外观 | 消息上显示元信息 |
| `show_user_avatar` | bool | auto | 外观 | 显示用户头像 |
| `show_task_progress` | bool | auto | 外观 | 对话中显示任务进度条 |
| `system_prompt` | string | confirm | 对话与助手 | 默认助手的系统提示词（当前为默认助手时生效） |
| `active_persona_id` | long | propose | 对话与助手 | 当前助手 id（-1=默认助手） |
| `quick_prompts` | json | confirm | 对话与助手 | 快捷提示（JSON 数组） |
| `favorite_models` | json | auto | 对话与助手 | 收藏的模型（JSON 字符串数组） |
| `chat_param_presets` | json | confirm | 对话与助手 | 模型参数预设列表（JSON 数组） |
| `chat_param_bindings` | json | auto | 对话与助手 | 助手与参数预设绑定表（JSON 对象，助手 id → 预设 id） |
| `daily_token_limit` | long | auto | 预算与统计 | 每日 token 上限（0=不限制） |
| `session_token_limit` | long | auto | 预算与统计 | 单会话 token 上限（0=不限制） |
| `daily_cost_limit_usd` | double 0.0..10000.0 | auto | 预算与统计 | 每日费用上限（美元，0=不限制） |
| `input_price_per_m` | double 0.0..1000.0 | auto | 预算与统计 | 输入价格（元/百万 token） |
| `output_price_per_m` | double 0.0..1000.0 | auto | 预算与统计 | 输出价格（元/百万 token） |
| `workspaces` | json | propose | 工作区 | SAF 工作区列表（JSON 数组） |
| `local_workspaces` | json | propose | 工作区 | 本地工作区列表（JSON 数组） |
| `active_workspace` | string | propose | 工作区 | 当前 SAF 工作区 URI |
| `active_local_workspace_id` | string | propose | 工作区 | 当前本地工作区 id |
| `perf_mode` | enum FAST\|GENTLE\|SLOW | auto | 性能与工具 | 性能模式 |
| `browser_eval_enabled` | bool | confirm | 性能与工具 | 允许浏览器执行脚本 |
| `tool_transport_preference` | enum AUTO\|LOCAL_FUNCTIONS\|PROVIDER_NATIVE | auto | 性能与工具 | 工具传输方式 |
| `model_capability_overrides` | json | confirm | 性能与工具 | 模型能力覆盖（JSON 对象） |
| `voice_stt_engine` | enum SYSTEM\|MODEL | auto | 性能与工具 | 语音识别引擎 |
| `lazy_plugin_schemas` | bool | auto | 性能与工具 | 延迟加载插件工具 schema（节省上下文） |
| `container_compat_mode` | bool | auto | 性能与工具 | Linux 容器兼容模式（默认开启，影响容器命令执行兼容层） |
| `mount_sdcard` | bool | confirm | 性能与工具 | Linux 环境挂载本机外部存储 |
| `base_url` | string | confirm | 供应商与网络 | API 基址 |
| `api_path` | string | confirm | 供应商与网络 | 对话补全路径 |
| `extra_headers` | string | confirm | 供应商与网络 | 附加请求头（JSON 对象） |
| `provider_id` | string | propose | 供应商与网络 | 当前供应商 id |
| `provider_configs` | json | propose | 供应商与网络 | 供应商配置列表（JSON 数组） |
| `api_key` | string | propose | 安全与权限 | API Key（只读脱敏；修改请到设置页） |
| `github_token` | string | propose | 安全与权限 | GitHub 令牌（只读脱敏） |
| `github_client_id` | string | propose | 安全与权限 | GitHub OAuth Client ID |
| `github_login` | string | propose | 安全与权限 | GitHub 登录名 |
| `github_name` | string | propose | 安全与权限 | GitHub 显示名 |
| `provider_key_pool` | json | propose | 安全与权限 | API Key 池（JSON） |
| `provider_cleartext_hosts` | json | propose | 安全与权限 | 允许明文 HTTP 的主机（JSON 对象） |
| `tool_permission` | enum ALLOW\|ASK\|DENY | propose | 安全与权限 | 工具默认权限 |
| `enabled_tools` | json | propose | 安全与权限 | 启用工具集（JSON 字符串数组） |
| `shell_allowlist` | string | propose | 安全与权限 | 命令白名单 |
| `root_channel` | bool | propose | 安全与权限 | 启用 Root 通道 |
| `search_enabled` | bool | propose | 安全与权限 | 联网搜索总开关 |
| `preferred_read_url_adapter` | string | propose | 安全与权限 | 首选网页读取器 |
| `device_vision` | bool | propose | 安全与权限 | 设备视觉（截屏注入） |
| `confirm_high_risk` | bool | propose | 安全与权限 | 高危工具二次确认 |
