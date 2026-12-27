// JS 插件示例：tools() 返回工具清单，每个工具用 invoke(args) 实现。
// 可用能力都在全局对象 host 上：log / kvGet / kvSet / kvDel / wsList / wsRead / wsWrite / http / github。
// host.github(pathOrUrl, method?, headersJson?, body?)：由宿主带上已登录的 GitHub token 代发请求
//（仅限 GitHub 官方域名，/path 自动补 api.github.com；未登录返回 {"error":"…"}），
// 返回 {status, headers, body} 的 JSON 字符串，例如 host.github("/user") 可读当前帐号。
var KEY = "demo.notes.all";

function readAll() {
  var raw = host.kvGet(KEY);
  if (!raw) return [];
  try {
    return JSON.parse(raw);
  } catch (e) {
    return [];
  }
}

function tools() {
  return [
    {
      name: "note_save",
      description: "保存一条笔记（持久保存在插件自己的键值存储里）",
      parameters: {
        type: "object",
        properties: { text: { type: "string", description: "笔记内容" } },
        required: ["text"]
      },
      invoke: function (args) {
        var all = readAll();
        all.push(args.text);
        host.kvSet(KEY, JSON.stringify(all));
        return "已保存第 " + all.length + " 条笔记：" + args.text;
      }
    },
    {
      name: "note_list",
      description: "列出已保存的全部笔记",
      parameters: { type: "object", properties: {} },
      invoke: function () {
        var all = readAll();
        if (all.length === 0) return "（还没有笔记）";
        var lines = [];
        for (var i = 0; i < all.length; i++) {
          lines.push((i + 1) + ". " + all[i]);
        }
        return lines.join("\n");
      }
    }
  ];
}
