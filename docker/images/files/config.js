// Frontend configuration
//var penpotFlags = "";
//var penpotOIDCName = "";
//var penpotGridHelpURI = "";
//var penpotPluginsListURI = "";
//var penpotHelpCenterURI = "";
//var penpotLearningCenterURI = "";
//var penpotFaqURI = "";
//var penpotHubURI = "";

// ---------------------------------------------------------------------------
// FORK MAINTENANCE NOTE:
// Everything below this block is a verbatim copy of the fork runtime
// customizations defined in `frontend/resources/config.js` (the plain
// `penpotAutoUnbindLibraryIds` assignment plus all the IIFEs at the end of
// that file). Keep both files in sync.
//
// Why this copy exists: Dockerfile.frontend copies the build bundle to
// /var/www/app/ and then OVERWRITES js/config.js with this file, so without
// this copy every fork customization would be silently lost inside the
// official docker image.
//
// Constraints for the content below (enforced by nginx-entrypoint.sh):
//  - the `//var penpotXXX = ...;` stub lines above must stay untouched
//    (they are the sed replacement targets for PENPOT_FLAGS, PENPOT_OIDC_NAME
//    and the *_URI variables);
//  - no line below may start with `//var ` and end with `;`.
// ---------------------------------------------------------------------------

// 从指定共享库拖入组件时，自动解绑实例（列表为库文件 file-id）
// Docker 部署: 可用环境变量 PENPOT_AUTO_UNBIND_LIBRARY_IDS 覆盖此默认值
// (逗号分隔, 由 nginx-entrypoint.sh 在启动时追加赋值, 优先级更高; 设为 none 可禁用)。
globalThis.penpotAutoUnbindLibraryIds = ["caf3ed7a-ac34-8165-8008-1fb0a074f9a9"];

(function () {
  // 直接读取 iframe 自身的完整地址（src 属性的值）
  var _iframeSrc = window.location.href;

  // 拦截 fetch
  var _origFetch = window.fetch;
  window.fetch = function (input, init) {
    init = init || {};
    init.headers = init.headers || {};
    if (_iframeSrc) {
      if (init.headers instanceof Headers) {
        init.headers.set("x-iframe-src", _iframeSrc);
      } else if (typeof init.headers === "object") {
        init.headers["x-iframe-src"] = _iframeSrc;
      }
    }
    return _origFetch.call(this, input, init);
  };

  // 拦截 XMLHttpRequest
  var _origOpen = XMLHttpRequest.prototype.open;
  var _origSend = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function () {
    this._penpotArgs = arguments;
    return _origOpen.apply(this, arguments);
  };
  XMLHttpRequest.prototype.send = function () {
    if (_iframeSrc && this._penpotArgs) {
      try { this.setRequestHeader("x-iframe-src", _iframeSrc); } catch (e) { }
    }
    return _origSend.apply(this, arguments);
  };

  // SPA 路由变化时同步更新（Penpot 使用 history API）
  var _origPushState = history.pushState;
  var _origReplaceState = history.replaceState;
  history.pushState = function () {
    _origPushState.apply(this, arguments);
    _iframeSrc = window.location.href;
  };
  history.replaceState = function () {
    _origReplaceState.apply(this, arguments);
    _iframeSrc = window.location.href;
  };
  window.addEventListener("popstate", function () {
    _iframeSrc = window.location.href;
  });
})();

(function () {
  // 右键菜单「插入表格行/列」生效的表格主组件 ID 集合(小写 uuid 字符串)。
  // 实例根 shape 的 :component-id 命中任一 ID 即显示菜单。
  // Docker 部署: 可用环境变量 PENPOT_TABLE_COMPONENT_IDS 覆盖此默认值
  // (逗号分隔, 由 nginx-entrypoint.sh 在启动时追加赋值, 优先级更高)。
  globalThis.penpotTableComponentIds = [
    "5140cbc1-cb3a-803f-8008-8977ae7bee03", // 1 基础组件 / Table 表格 (flex table 库)
  ];
})();

(function () {
  // 进入 workspace 时, 「素材」侧边栏默认展开的共享库及其二级分类。
  // libraryId 为库文件 file-id; groups 为组件 path 前缀 (与组件的 :path 一致,
  // 用 " / " 分隔, 支持中文)。仅预置展开状态, 不会把左侧栏切到「素材」。
  // 同一会话内用户手动收起后不再重置, 刷新页面会重新预置(open-status 在内存)。
  // Docker 部署: 可用环境变量 PENPOT_DEFAULT_EXPANDED_ASSET_GROUPS 覆盖
  // (必须是合法 JSON 数组, 由 nginx-entrypoint.sh 校验后追加赋值, 优先级更高;
  // 校验不通过则保留此处默认值; 设为 [] 可禁用)。
  globalThis.penpotDefaultExpandedAssetGroups = [
    {
      libraryId: "40e06342-8830-80d6-8008-9b0e302c3f65",
      groups: ["_Utilities"],
    },
  ];
})();

(function () {
  // 调色盘(颜色面板)库选择菜单 `palette-menu`(color_palette_ctx_menu)
  // 默认选中的共享库 file-id。打开调色盘时默认选中该库, 而不是「最近颜色」。
  // 仅当该库已加载并出现在 refs/libraries 中、且不是当前文件时才生效,
  // 否则回退到「最近颜色」。同一会话内用户手动切换后不再重置, 刷新页面会重新预置。
  // Docker 部署: 可用环境变量 PENPOT_DEFAULT_PALETTE_LIBRARY 覆盖
  // (由 nginx-entrypoint.sh 追加赋值, 优先级更高; 设为 none 则回退「最近颜色」)。
  globalThis.penpotDefaultPaletteLibrary =
    "40e06342-8830-80d6-8008-9b0e302c3f65";
})();

(function () {
  // 隐藏 workspace 的「变量(Tokens)」UI, 共三处: 左侧面板的 Tokens Tab、
  // 取色器中的变量区块、右侧属性面板已应用变量行上的「变量列表」按钮。
  // 已应用变量的名称/药丸与解绑按钮不受影响, 组件库的 token 导入也不受影响。
  // Docker 部署: 可用环境变量 PENPOT_HIDE_TOKENS=false 恢复显示
  // (true/false/1/0/t/f, 由 nginx-entrypoint.sh 追加赋值, 优先级更高;
  // 未设置或非法值则保留此处默认值; 需刷新页面生效)。
  globalThis.penpotHideTokens = true;
})();

(function () {
  // 以 iframe 方式嵌入第三方系统时的父窗口源, 形如 https://portal.example.com。
  // 用途: (1) 向父窗口发 postMessage「就绪」消息时的 targetOrigin;
  //      (2) 校验父窗口回传凭据消息的 event.origin。
  // 支持逗号分隔的多个 origin(逗号/空白皆可作分隔符), 单条为裸 origin
  // (scheme://host[:port], 可带一个结尾 /)或 *.<domain> 通配子域:
  // https://*.example.com 匹配 example.com 本身及其任意层级子域,
  // scheme 与端口须一致。任意一条通配即以 "*" 为 postMessage 目标
  // (targetOrigin 无法表达通配主机名); 凭据校验仍逐条进行(通配条目按裸域+子域匹配)。
  // 特殊值 none(大小写不敏感)= 无条件跳过校验: 接受任意窗口的凭据,
  // 仅作用于 postMessage 层, 不影响 nginx 的嵌入控制(X-Frame-Options/CSP)。
  // 留空或全部条目非法则回退 "*", 即任何能触达本页面的窗口都可注入凭据
  // (日志 warn 提示未配置), 生产环境务必配置。
  // 注意: 跨源嵌入还需 nginx 放开嵌入控制(设 PENPOT_EMBED_PARENT_ORIGIN
  // 生成 frame-ancestors, 或由外部 nginx 自管), 否则页面无法被嵌入。
  // Docker 部署: 可用环境变量 PENPOT_EMBED_PARENT_ORIGIN 覆盖
  // (由 nginx-entrypoint.sh 逐条校验后追加赋值, 优先级更高;
  // 非法条目丢弃并告警, 全部非法则保留此处默认值; 设为 none 则清空)。
  globalThis.penpotEmbedParentOrigin = "";
})();

(function () {
  // 嵌入时等待父窗口回传凭据的最长时间(毫秒), 即启动门阶段 1 的时长。超时后
  // 不再立即以未登录态启动, 而是进入启动门的探测期(cookie 探测 + ready 重发),
  // 凭据或可用 cookie 任一就绪即以认证态启动; 超过启动门上限(默认 30s,
  // 见 frontend/resources/config.js 的 penpotEmbedBootDeadlineMs)才降级为未登录启动。
  // Docker 部署: 可用环境变量 PENPOT_EMBED_TIMEOUT_MS 覆盖
  // (只接受纯数字, 由 nginx-entrypoint.sh 校验后追加赋值, 优先级更高)。
  globalThis.penpotEmbedTimeoutMs = 5000;
})();

(function () {
  // 宿主 AI 助手 JS SDK 的 script 地址(「x-front」助手 tab)。非空且当前页面
  // 处于 iframe 嵌入态时, workspace 显示 AI 助手 tab 并从此地址加载 SDK;
  // 留空(默认)则隐藏该 tab。接受绝对 http(s) URL 或以 / 开头的根相对路径;
  // 空串/纯空白一律按未配置处理(前端会归一成 null)。
  // 注意: 仅在 iframe 嵌入场景生效, 跨源嵌入须同时配置 PENPOT_EMBED_PARENT_ORIGIN,
  // 否则嵌入本身就会被 X-Frame-Options/CSP 拦下。
  // Docker 部署: 可用环境变量 PENPOT_X_FRONT_SDK 覆盖此默认值
  // (由 nginx-entrypoint.sh 校验后追加赋值, 优先级更高; 非法值保留默认并告警;
  // 设为 none 则清空)。
  globalThis.penpotXFrontSdk = "";
})();

(function () {
  // AI 助手 SDK init 配置的三个必填字符串(fork 功能): appName / agentId /
  // skillName, 由 X_Assistant.init 消费; skillName 同时作为 SDK 的
  // defaultSkillName。下方另有三个可选值 penpotXFrontPlatformEnv /
  // penpotXFrontPrompts / penpotXFrontWelcomeRender。
  // 仅当 penpotXFrontSdk 非空且处于同源 iframe 嵌入态时才有
  // 意义(助手 tab 还需宿主页面在同源 sessionStorage 写入 EBEE_USER_KEY 提供
  // idToken)。留空(默认)等价未配置, 前端归一为 null 后助手 tab 会立即进入
  // 配置缺失错误态(日志以 :missing-config 列出缺失项)。
  // Docker 部署: 可用环境变量 PENPOT_X_FRONT_APP_NAME /
  // PENPOT_X_FRONT_AGENT_ID / PENPOT_X_FRONT_SKILL_NAME 覆盖此默认值
  // (由 nginx-entrypoint.sh 经 js_escape 转义后追加赋值, 优先级更高;
  // 空串或纯空白等价未设, 不追加)。
  globalThis.penpotXFrontAppName = "";
  globalThis.penpotXFrontAgentId = "";
  globalThis.penpotXFrontSkillName = "";
  // 可选的平台环境, 作为 init 参数 xPlatformEnv 传给 SDK; 留空(默认)则该键
  // 不传给 SDK(SDK 侧读到 undefined), 不影响助手 tab 启动。
  // Docker 部署: 可用环境变量 PENPOT_X_FRONT_PLATFORM_ENV 配置(规则同上)。
  globalThis.penpotXFrontPlatformEnv = "";
  // 可选的推荐提示词列表, 作为 init 参数 prompts 传给 SDK; 一个半角 | 分隔的
  // 字符串, 前端按 | 切分、每段去首尾空白、空白段忽略; 重复的提示词只保留
  // 第一条(顺序不变)。留空(默认)传空数组, 不影响助手 tab 启动。
  // 注意: 半角 | 一律是分隔符, 没有转义 — 它出现在哪, 提示词就从那里被切成
  // 两条(不会报错); 需要竖线字符时请用全角 ｜。
  // Docker 部署: 可用环境变量 PENPOT_X_FRONT_PROMPTS 配置(值需加引号)。
  globalThis.penpotXFrontPrompts = "";
  // 可选的欢迎语(新对话顶部的欢迎部分), 作为 init 参数 welcomeRender 传给 SDK;
  // 值是欢迎内容字符串(一般是 HTML 片段), Penpot 原样透传、不解析。留空(默认)则
  // 该键不传给 SDK(SDK 用自身默认欢迎语), 不影响助手 tab 启动。
  // Docker 部署: 可用环境变量 PENPOT_X_FRONT_WELCOME_RENDER 配置(规则同上;
  // compose 里取值须加引号, 多行标记建议用 |- 块标量)。
  globalThis.penpotXFrontWelcomeRender = "";
  // 可选的助手会话缓存上限: 每个 profile 记忆最近 N 个文档的最后会话(LRU,
  // 超限淘汰最旧; 时间按最近保存/恢复计, 假设时钟单调)。默认 20; 直接编辑
  // 本文件时小数会被截断取整, 非正整数/无法解析回退 20。Docker 部署: 可用
  // 环境变量 PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES 配置(必须是至多六位的正整数,
  // 由 nginx-entrypoint.sh 校验后追加赋值, 优先级更高; 非法值告警并保留
  // 此处默认)。
  globalThis.penpotXFrontSessionCacheMaxFiles = 20;
})();

(function () {
  // 「新手基础操作」弹窗三张卡片的视频地址。改这里即可, 无需重新编译前端。
  // 键名对应卡片 id: click-through / table-shortcuts / component-library。
  // 某张卡片缺地址或为空字符串时, 弹窗仍显示, 该卡走占位文案。
  // Docker 部署: 可用环境变量 PENPOT_BEGINNER_GUIDE_VIDEOS 覆盖
  // (必须是合法 JSON 对象 {id: url, ...}, 由 nginx-entrypoint.sh 校验后追加赋值,
  // 优先级更高; 校验不通过则保留此处默认值; 设为 {} 可清空全部地址)。
  globalThis.penpotBeginnerGuideVideos = {
    "click-through": "",
    "table-shortcuts": "",
    "component-library": ""
  };

  // 是否在首次进入 workspace 时弹出「新手基础操作」, 以及帮助中心下拉是否
  // 展示「新手引导视频」。false: 首次不弹窗, 下拉也不出该条目。需刷新页面生效。
  // Docker 部署: PENPOT_SHOW_BEGINNER_GUIDE=false 关闭
  // (true/false/1/0/t/f, 由 nginx-entrypoint.sh 追加赋值, 优先级更高;
  // 未设置或非法值则保留此处默认值)。
  globalThis.penpotShowBeginnerGuide = true;
})();

(function () {
  var blockedPaths = ['/auth/login', '/auth/register',];
  function isBlocked(path) {
    return blockedPaths.some(function (bp) { return path.indexOf(bp) !== -1; });
  }
  function blockAuthPages() {
    var path = window.location.hash ? window.location.hash.replace('#', '') : window.location.pathname;
    if (isBlocked(path)) {
      document.body.innerHTML = '<div style="display:flex;align-items:center;justify-content:center;height:100vh;font-family:sans-serif;color:#333;font-size:1.2rem;">此页面已被禁用</div>';
    }
  }
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', blockAuthPages);
  } else {
    blockAuthPages();
  }
  var origPushState = history.pushState;
  history.pushState = function () {
    origPushState.apply(this, arguments);
    blockAuthPages();
  };
  window.addEventListener('popstate', blockAuthPages);
  var origReplaceState = history.replaceState;
  history.replaceState = function () {
    origReplaceState.apply(this, arguments);
    blockAuthPages();
  };
  document.addEventListener('dblclick', function(event) {
    window.parent.postMessage({
     type: 'iframe-dblclick',
     data: {}
    }, '*')
  })
})();
