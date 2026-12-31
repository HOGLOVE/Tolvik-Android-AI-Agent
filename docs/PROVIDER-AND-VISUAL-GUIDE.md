# Provider, API Key Pool & Visual Endpoint Guide

> Language / 语言：[English](PROVIDER-AND-VISUAL-GUIDE.md) | [简体中文](PROVIDER-AND-VISUAL-GUIDE.zh-CN.md)

This guide covers multi-key pool scheduling, model list management, image/video generation endpoint routing, custom headers, and weak-network recovery in Tolvik.

## 1. Multi-API Key Pool

Under **Provider Detail → Key Pool**, you can configure multiple API keys for a single provider to avoid interruptions from rate limits or quota exhaustion.

### Scheduling Strategies

| Strategy | Best For | Behavior |
|---|---|---|
| **Round robin (Recommended)** | Balancing equal-quota keys | Assigns available keys sequentially across new runs |
| **Priority** | Primary + fallback keys | Prefers keys ordered earlier (reorder with `↑`/`↓`), falling back automatically on cooldown or errors |
| **Random** | Spreading load across large pools | Picks an available key at random for each run |
| **Least used** | Even cumulative consumption | Selects the available key with the lowest historical call count |
| **Session sticky** | Maximizing prompt cache hits | Pins a conversation session to the same key whenever available |

### Health & Cooldown Rules

- **No mid-stream key switching**: A single run stays pinned to one key during streaming and tool calls to preserve protocol state. Automatic failover only occurs before side effects on explicit HTTP 401/403/429 responses.
- **HTTP 429 rate limits**: Respects the server `Retry-After` header; keys automatically rejoin scheduling once the countdown finishes.
- **HTTP 401 auth errors**: Marks a diagnostic alert and applies a short cooldown. Use **Reset status** or **Edit** to replace the secret.
- **Weak-network drops**: Transient transport drops (`Broken pipe` / connection reset after backgrounding or network switches) evict idle sockets and retry without marking healthy keys invalid.
- **Unsaved drafts**: After toggling switches, reordering, or adding keys, an unsaved-changes banner appears above **Save key pool**; save first before running per-key connectivity tests.

## 2. Model List Management

Under **Provider Detail → Models**:

- The top card highlights the current default model with a one-tap **Test connection** action (sends a real `max_tokens=1` chat request to verify Base URL, API path, and model ID end-to-end).
- After clicking **Fetch**, use the instant search bar and **All / Reasoning / Vision/Video** filter chips to locate and batch-save models.

## 3. Visual Generation Endpoints (Image & Video)

If your chat endpoint differs from your image or video generation endpoints, configure **Image Endpoint** and **Video Endpoint** independently under **Provider Detail → Advanced → Visual generation endpoints** (they share the provider's API key).

### URL Resolution & Placeholders

- **Base URL inheritance**: Leave Image/Video Base URL blank to inherit the main Base URL.
- **Default paths**:
  - Image path: `/images/generations`
  - Video submit path: `/videos/generations`
  - Video result poll path: defaults to `<video submit path>/{id}` when left blank.
- **Poll path placeholders**: Supports `{id}` and `{model}` placeholders (for example `/async-result/{id}` or `/tasks/{id}?model={model}`), or a full same-origin `https://` URL.
- **Live URL preview & reset**: Both cards display the live **Resolved request URL** (and **Result poll URL** for video) as you type. Tap **Reset default** to clear custom overrides in one tap.

## 4. Custom Request Headers

Under **Advanced → Custom headers**, enter one `Key: Value` pair per line. A live validator below the input reports the count of recognized headers and flags exact line numbers for any malformed lines before you save.
