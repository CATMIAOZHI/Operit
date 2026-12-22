package com.ai.assistance.operit.core.tools

import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.core.tools.defaultTool.ToolGetter
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.typeVaultValue
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.currentHttpsHost
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.typeVaultTotp
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameterSchema
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.features.orbit.OrbitMemoryScope
import com.ai.assistance.operit.features.orbit.OrbitVault
import com.ai.assistance.operit.features.orbit.OrbitOAuth
import com.ai.assistance.operit.features.orbit.OrbitOAuthProtocol
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Secure Vault: Orbit never sees a saved value. */
internal object OrbitVaultTools {
    const val NAME = "orbit_vault"
    private const val MAX_RESPONSE = 20_000
    /** How much of a reply is read at most; only its first [MAX_RESPONSE] characters are shown. */
    private const val MAX_READ_BYTES = 2 * 1024 * 1024
    /** One card per site in a turn: asking again soon after points back to that card. */
    private const val CARD_REPEAT_MS = 5 * 60_000L
    /** Most entries one list returns. */
    private const val LIST_LIMIT = 60
    private val sentCards = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** The login Orbit last filled in each Orbit (site, user name, when), so a code for that same account follows it. */
    private val lastLogin = java.util.concurrent.ConcurrentHashMap<String, Triple<String, String, Long>>()

    val prompt = ToolPrompt(
        name = NAME,
        description = "密码凭据保险箱：保存和使用登录密码、API 密钥、公开客户端 OAuth 登录、两步验证、通行密钥。你永远看不到保存的值；两步验证只给你当前验证码。",
        parametersStructured = listOf(
            ToolParameterSchema("action", description = "request_login/request_new_password/request_api_key/request_oauth/request_update/request_totp/request_chatgpt_login/request_account_login/list/fill/totp_code/show_totp/use_passkey/http_request/terminal/env/delete", required = true),
            ToolParameterSchema("page_url", description = "request_login / request_new_password：网站登录页（或注册、重设密码页）的 https 地址。request_totp：可选，正在开启两步验证的网站页面，保存后可以在这个网站上自动填验证码", required = false),
            ToolParameterSchema("username_hint", description = "request_login / request_new_password / request_totp：可选，预填的用户名或账号", required = false),
            ToolParameterSchema("provider", description = "request_api_key / request_oauth：服务名，比如 OpenWeather。request_totp：可选，网站名，比如 GitHub；不知道就不填。request_account_login：claude / grok / antigravity / command_code", required = false),
            ToolParameterSchema("api_hosts", description = "request_api_key / request_oauth：凭据只能发往的主机，逗号分隔。终端密钥给了 env_name 时可不填；工具包密钥给了 package_name 时禁止填", required = false),
            ToolParameterSchema("authorization_url", description = "request_oauth：服务商官方 https 授权地址，可含 access_type 等公开参数", required = false),
            ToolParameterSchema("token_url", description = "request_oauth：服务商官方 https token 地址；必须与 authorization_url 主机、端口一致，跨来源请改用专用账号登录或 request_api_key", required = false),
            ToolParameterSchema("client_id", description = "request_oauth：已注册的公开客户端 ID；回调 URI 必须登记为 ${com.ai.assistance.operit.BuildConfig.APPLICATION_ID}.orbit-oauth://callback/oauth2", required = false),
            ToolParameterSchema("scope", description = "request_oauth：最少需要的授权范围，空格分隔", required = false),
            ToolParameterSchema("oauth_flow", description = "request_oauth：只支持 authorization_code_pkce（默认）；device flow 不支持，改用 request_api_key", required = false),
            ToolParameterSchema("client_auth", description = "request_oauth：只支持 none（默认）。需要 client_secret 的服务不支持，改用 request_api_key，绝不向用户要 client_secret", required = false),
            ToolParameterSchema("placement", description = "request_api_key：bearer（默认）、header:<名字> 或 query:<参数名>", required = false),
            ToolParameterSchema("package_name", description = "request_api_key：可选，要这把密钥的工具包名（比如 tavily）。给了它就必须给 env_name，填这个包要的环境变量名；密钥只交给这个包，不进终端", required = false),
            ToolParameterSchema("env_name", description = "request_api_key / request_update：可选，代理做不到时（要签名、SDK、多把密钥、脚本登录）请求载入终端的变量名，大写，比如 ALIYUN_ACCESS_KEY_SECRET；用户在卡片上决定是否允许。配 package_name 时必填，是该工具包读的变量名，不授予终端访问，也不需要 env_reason", required = false),
            ToolParameterSchema("env_reason", description = "request_api_key：给了 env_name 且没有 package_name 时必填；工具包密钥不需要。request_update：可选。一句话告诉用户为什么需要在终端里用", required = false),
            ToolParameterSchema("domain", description = "list：可选，只列这个网站的", required = false),
            ToolParameterSchema("credential_id", description = "request_update/fill/totp_code/show_totp/use_passkey/http_request/terminal/env/delete：保险箱条目编号（来自 list）。fill 验证码时可省略", required = false),
            ToolParameterSchema("field", description = "fill：username、password 或 totp_code", required = false),
            ToolParameterSchema("user_check", description = "use_passkey：可选，默认 false。true：放卡片请用户验证身份、确认下一次登录；浏览器返回的 Passkey 一行叫你用时才用", required = false),
            ToolParameterSchema("ref", description = "fill：浏览器快照里输入框的 ref；填 totp_code 时可省略，自动找验证码输入框", required = false),
            ToolParameterSchema("submit", description = "fill：填完后是否按回车，默认 false", required = false),
            ToolParameterSchema("url", description = "http_request：https 地址，主机必须在这个密钥的 api_hosts 里", required = false),
            ToolParameterSchema("method", description = "http_request：GET（默认）/POST/PUT/PATCH/DELETE", required = false),
            ToolParameterSchema("headers", description = "http_request：可选，JSON 对象", required = false),
            ToolParameterSchema("body", description = "http_request：可选，请求正文", required = false),
            ToolParameterSchema("relogin", description = "request_chatgpt_login / request_account_login：true 表示账号虽然存着、但用起来明确报登录已失效、要重新登录，放一张重新登录卡片", required = false),
        ),
        details = """
  - 需要登录或 API 密钥时，先 list 看有没有存过；没有就用 request_login / request_api_key。要注册新账号或重设密码时用 request_new_password，用户在卡片里设一个新密码（输两遍，也可以一键生成）。这会立刻在聊天里放一张安全卡片，然后马上返回，不会等用户。用户点卡片、在弹出的输入框里填，值直接存进保险箱，不经过聊天。只能在和用户的聊天里用。
  - 放完卡片就结束这一轮，可以简单说一句“卡片在下面，填好我接着弄”。用户保存后你会收到一条隐藏通知，再接着做；用户不填或关掉卡片，你什么都不会收到，不要追问，也不要为同一个网站再放一张卡（再要会返回 already_sent，指向已经放的那张）。
  - request_api_key 之前，先从服务商的官方文档查清认证方式。走 http_request/terminal 代理时还要查清 API 主机名（api_hosts），再定 placement。工具包密钥不能传 api_hosts，按工具包要求填写 env_name。卡片建好后 placement 改不了，填错只能重新放一张让用户再填。保存时不会检查密钥对不对，第一次真实调用才知道；返回 401/403 时先查请求有没有带上密钥、placement 对不对，再怀疑密钥本身。
  - OAuth 用 request_oauth：先查服务商官方文档，确认公开客户端支持授权码 + PKCE S256、不需要 client_secret，并允许登记回调 ${com.ai.assistance.operit.BuildConfig.APPLICATION_ID}.orbit-oauth://callback/oauth2。传 provider、authorization_url、token_url、client_id、scope、api_hosts。卡片马上返回，用户在系统浏览器授权，token 由 App 直接存保险箱，成功后收到隐藏通知；取消不通知。用 http_request 调 API，过期且有 refresh_token 时 App 自动刷新。OAuth 暂不支持 terminal/env。不能保证每家服务都支持；要 client_secret、device flow 或不接受此回调的服务，明确说明做不了，改用 request_api_key。不要索要或伪造客户端密钥，也不要在 Orbit 浏览器里走 OAuth。
  - 已经存过的密码或 API 密钥要改（用户换了密码、密钥过期、要允许或不再允许在终端里用）：用 request_update 加 credential_id，在聊天里放一张更新卡片。用户可以换新值（留空就不换）、改登录的用户名，也可以打开或关掉“允许在终端使用”。想在终端用时可以带 env_name 和 env_reason；不带的话沿用原来的变量名，没有就自动起一个。保存后你会收到隐藏通知，说明改了什么、变量名是什么。OAuth 登录不能更新，要重连就用 request_oauth。
  - http_request/terminal 代理不支持签名认证（如 AWS 签名）、一次使用多个密钥或用账号密码做 API 认证；不要硬套最接近的一种。用户通过卡片允许 env 后，可以用脚本/SDK 完成这些认证。
  - 要签名的请求（阿里云、AWS）、只认环境变量的 SDK、一次要两把密钥（每把各放一张卡）这类代理做不到的情况，可以在 request_api_key 里加 env_name 和 env_reason，请用户允许把密钥载入终端。用户打开了开关，保存后才能用 env；没打开就只能走代理，或者直说做不到。能用代理时不要要 env_name。
  - 绝不要让用户把密码、密钥、验证码发在聊天里。用户主动发了，也不要复述、不要存进记忆或文件。
  - 两步验证（身份验证器 / Authenticator / 2FA，6–8 位验证码）：先 list 看有没有 kind=totp 的条目（site 是网站名，linked_sites 是用户关联的网站）。
    · 网站登录要验证码、条目的 linked_sites 包含当前网站：用 fill 加 field=totp_code。credential_id 可省略（按当前网页找；你刚填过哪个账号的密码就优先那个账号；还分不清会让你问用户选哪个），ref 也可省略（自动找验证码输入框，拆成多格的也一次填好）。只返回填没填好，验证码不会给你。
    · 条目没关联当前网站：用 totp_code 加 credential_id 拿当前验证码和剩余秒数，马上自己填（拆成多格就逐格填）；剩余不到 5 秒就等它换新再拿。
    · 要用户自己输（手机 App、别的设备、用户问验证码）：用 show_totp 加 credential_id 放一张验证码卡片，用户验证指纹后在卡片上看实时验证码、点复制；不要把数字写在回复里，回复发出时它可能已经过期。
    · 登录时要验证码、保险箱里却没有：这个账号的两步验证在别的验证器里。请用户用原来的验证器（比如 Google 验证器）看验证码，或者用网站的恢复码、备用验证方式；也可以用 orbit_browser_handoff 请用户在这个页面自己输入。这时不要放添加卡片，用户手上没有二维码。验证码一直不对时，提醒用户核对网站和账号、等下一轮验证码，或检查手机时间是否准确。
    · 只有用户想添加、开启、绑定或换绑两步验证（网站正在显示设置二维码），或者要把别的验证器里的账号搬进来时，才用 request_totp 放添加卡片，不用先问是哪个网站：知道就写 provider，正在网站的开启页面就带 page_url（可带 username_hint），不知道就都不填。用户可以用相机扫码、识别相册图片或 Orbit 当前网页上的二维码、粘贴链接、输入密钥，也能一次导入 Google 验证器导出的多个账号。保存后你会收到隐藏通知。
    · 删除两步验证：delete 会放一张确认卡片，用户确认了才删，你不会收到结果。删之前提醒用户先在网站上关掉或换绑两步验证。
    · 你永远拿不到两步验证的密钥本身；验证码只在当下用，不要存进记忆或文件。短信、邮件验证码不归这里管。
  - 登录：先用浏览器打开该网站的登录页、拿快照，再用 fill 把用户名或密码填进对应输入框。只能填到同一网站的 https 页面。
  - 通行密钥（passkey，list 里 kind=passkey）：网站支持用通行密钥登录、list 里又有这个网站的，每次登录都先调 use_passkey 加 credential_id 选好账号，再在当前标签页点“用通行密钥登录”，App 会自动完成签名，不用填任何东西。带 needs_user_permission 的，use_passkey 会放一张批准卡片：用户可以只允许这一次（30 分钟内、一次登录），也可以始终允许；放完就结束这一轮，同意后你会收到隐藏通知，再去点网页上的按钮。只允许一次的用完就没了，下次登录要再请求。始终允许的平时直接用，但有的网站要用户本人确认这次登录，Passkey 一行会说，这时再调 use_passkey 并加 user_check=true。网页要通行密钥时发生了什么，看浏览器返回里的 Passkey 一行。你不能创建通行密钥：网站提示创建、用户也想要时，用 orbit_browser_handoff 请用户自己点，创建后默认存进保险箱；用户没提就跳过。
  - list 里带 needs_user_permission 的登录或两步验证是用户自己存的（自己添加、导入，或在别的 App 里登录时存的）。第一次用它 fill、totp_code 或 env，会自动在聊天里放一张批准卡片并返回，不会填；这时结束这一轮，简单说一句“要你点一下同意”。用户验证指纹同意后你会收到隐藏通知，再调一次就行，以后不用再问。用户拒绝就别再要，换别的办法或请用户自己登录（验证码可以用 show_totp 让用户自己看，这个不用批准）。你自己通过卡片存的密码和两步验证不用批准。
  - API：用 http_request，宿主会把密钥加到请求里，只发往存密钥时登记的主机，返回里的密钥会被打码。
  - 终端里用 API 密钥（脚本、curl、python）：先 terminal 拿这个密钥的替身值（surrogate）和本机代理地址。脚本把替身值放在密钥原本的位置：Authorization 头、Basic 认证的“用户名:密钥”（比如 curl -u 'api:<替身值>'）、自定义头、查询参数或网址路径（比如 Telegram 的 /bot<替身值>/sendMessage），再把请求地址里的 https:// 换成代理地址，比如 https://api.github.com/user 改成 <proxy_base>api.github.com/user。代理核对替身值和主机，只在请求发出的那一刻换成真密钥，返回里的密钥会被打码。替身值不是密钥，可以写进脚本；密钥重新保存或删除后它就失效，代理地址在 App 重启后也可能变，连不上或提示过期就再调一次 terminal。只支持 API 密钥，登录密码不能在终端用。
  - 用户允许载入终端的密钥或密码（list 里有 env_name）：调 env 拿一行载入命令，在同一条终端命令里先执行它再跑脚本，比如 `<命令> && python sign.py`，脚本从环境变量读取。登录密码还会把用户名载入成 <env_name>_USERNAME。不要 echo、打印、写进文件或记忆，也不要把值放进命令行参数；工具输出里出现会被打码。值更新后旧命令会失效，再调一次 env。
  - 汇报时只说用没用成，不要说出任何保存的值。
  - 子代理只能用已经存好的条目：list、fill 用户名或验证码、totp_code、use_passkey（用户已允许的）、http_request、terminal、env；不能填密码，不能放卡片（各种 request_），也不能 delete。网站要登录时，用 orbit_browser_handoff 请用户在这个页面登录；做不到就写上登录页网址和要接着做的页面、步骤，交给主代理登录（同一个 Orbit 的浏览器通常共享登录，之后重新打开页面确认）。其他需要也停下来，在结果开头写清楚要哪个动作和参数，交给主代理。
  - 工具包要 API 密钥（use_package 或 orbit_packages list 提示缺环境变量）：用 request_api_key 加 package_name 和 env_name（那个包要的变量名，原样大写），provider 写服务名，不传 api_hosts，不需要 env_reason。用户保存后，这个包运行时会读到它，别的包和终端都拿不到；不用把它填进主程序的环境变量。
  - 要用 ChatGPT 账号的功能（Codex 模型、codex_draw 绘图、codex_search 搜索）还没登录时，用 request_chatgpt_login 放一张登录卡片，用户点它登录，成功后你会收到隐藏通知。已经登录会直接告诉你。
  - “已经登录”只表示 App 里存着账号，不保证还能用。用这个账号时明确报登录已失效、需要重新登录，就再调一次并加 relogin=true，放一张重新登录卡片；只是报 HTTP 错误码或让稍后再试的，先过一会儿重试，别急着让用户重新登录。
  - 用户想用 Claude、Grok、Antigravity 或 Command Code 账号（订阅登录，不用 API 密钥；grok_draw 绘图、grok_video 视频和 grok_search 搜索也用 Grok 账号）时，用 request_account_login 加 provider 放一张账号登录卡片。用户在卡片里登录，成功后你会收到隐藏通知；已经登录会直接告诉你。登录后还要有对应的模型配置才能当模型用：没有就由你用 orbit_models 的 request_create 加对应 provider 申请新建（endpoint、models 不用填，用户在卡片上勾模型），再用 request_use 申请切换。
""",
    )

    fun execute(context: Context, tool: AITool): ToolResult = runBlockingIoPreservingToolRuntimeContext {
        try {
            val caller = ToolExecutionManager.currentToolRuntimeContext()?.callerChatId
            val orbit = checkNotNull(OrbitMemoryScope.owner(context, caller)) { "This is not an Orbit chat" }
            // The Orbit's chat with the user or one of its side chats, as OrbitPreferences.orbitForChat.
            fun inUserChat() = caller != null && (orbit.chatId == caller || orbit.sideChats.any { it.chatId == caller })
            // An Orbit's subagent (of its chat or of a task): neither its chat with the user nor a
            // task's own chat, as in OrbitTools.visibility. It uses saved entries; cards for the user
            // and deleting are left to the main chat. Looked up only by the actions that need it.
            suspend fun inSubagent() = !inUserChat() && caller?.let {
                com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).orbitTaskDao().binding(it)
            }?.let { it.chatId == it.rootChatId } != true
            suspend fun requireUserChat(what: String) {
                if (inUserChat()) return
                error(if (inSubagent()) "$what only works in the main Orbit chat with the user; a subagent cannot do it. " +
                    "Stop here and put at the top of your final result what you needed: this action with every argument " +
                    "you would have passed to it (all public; no saved values) and what it is for. Whoever started you " +
                    "passes it on; the main agent asks the user with the card and goes on once it is saved."
                    else "$what only works in a chat with the user; ask the user in chat")
            }
            val args = tool.parameters.associate { it.name to it.value }
            fun arg(name: String) = args[name]?.trim().orEmpty()
            suspend fun entry() = OrbitVault.entries(context, orbit.id).firstOrNull { it.id == arg("credential_id") }
                ?: error("No vault entry with that credential_id; use list")
            // A password or two-step key the user saved themselves (added, imported, or saved from another app): Orbit
            // asks once with a card, and the user allows it with their fingerprint.
            suspend fun askToUse(e: OrbitVault.Entry): JSONObject {
                val totp = e.kind == OrbitVault.TOTP
                val passkey = e.kind == OrbitVault.PASSKEY
                val what = if (totp) "two-step key" else if (passkey) "passkey" else "login"
                // Always allowed already, but the next sign-in is to be confirmed by the user themselves.
                val confirmOnly = passkey && OrbitVault.usableByOrbit(e)
                val again = if (totp) "totp_code" else if (passkey) "use_passkey" else "fill or env"
                if (confirmOnly && !inUserChat()) error("The user has to confirm this passkey sign-in to ${e.site}, and only the chat with " +
                    "the user can ask. " + if (inSubagent()) "Stop here and put at the top of your final result that the main agent has to sign " +
                    "in there itself: use_passkey with credential_id ${e.id} and user_check=true, then the page's passkey button in its own browser page."
                    else "Tell the user there.")
                if (!inUserChat()) error(if (inSubagent()) "The user saved this $what for ${e.site} themselves and has not " +
                    "let Orbit use it yet; a subagent cannot ask. Stop here and put at the top of your final result that " +
                    "credential_id ${e.id} (${e.site}) needs the user's OK: the main agent calls $again with it in the " +
                    "chat, which puts up an approval card." +
                    (if (passkey) " A yes for one sign-in counts only for the main agent's own browser page, so it signs in there itself."
                    else "")
                    else "The user saved this $what for ${e.site} themselves and has not let Orbit use it yet. Only the chat " +
                        "with the user can ask; tell the user there.")
                val approval = com.ai.assistance.operit.features.orbit.OrbitVaultAllow.ask(context, orbit, caller!!, e)
                return JSONObject().put("approval_id", approval.id).put("state", approval.state)
                    .put("needs_user_permission", true)
                    .put("note", if (confirmOnly) "A card asking the user to confirm this sign-in is now in the chat. " +
                        "End this turn now with one short line. When they confirm you get a hidden note; then press the page's passkey " +
                        "sign-in button again within 30 minutes."
                        else if (passkey) "This passkey is the user's, so using it needs their OK. An approval card is now " +
                        "in the chat, where they allow it for one sign-in or always. End this turn now with one short line. " +
                        "When they allow it you get a hidden note; then press the page's passkey sign-in button (again), within " +
                        "30 minutes if it was for one sign-in."
                        else "The user saved this $what themselves, so it needs their OK once. An approval card is now " +
                        "in the chat. End this turn now with one short line. When the user allows it you get a hidden note; " +
                        "then call this again. After that you can use it without asking. Never ask for the ${if (totp) "code" else "password"} in chat.")
                    .put(com.ai.assistance.operit.features.orbit.OrbitChatCards.KEY,
                        com.ai.assistance.operit.features.orbit.OrbitChatCards.approval(orbit.id, approval))
            }
            val result: Any = when (arg("action")) {
                "request_account_login" -> {
                    requireUserChat("The login card")
                    val id = arg("provider").lowercase().replace(' ', '_')
                    val provider = com.ai.assistance.operit.features.orbit.OrbitChatCards.accountProviders[id]
                        ?: error("provider must be claude, grok, antigravity or command_code. For ChatGPT use request_chatgpt_login; " +
                            "for an API key use request_api_key.")
                    val label = com.ai.assistance.operit.features.orbit.OrbitChatCards.accountLabel(provider)
                    val signedIn = com.ai.assistance.operit.data.api.ProviderAccountManager.get(context, provider).account.value != null
                    val relogin = signedIn && arg("relogin").equals("true", ignoreCase = true)
                    val key = "${caller.orEmpty()}|account_login|$id|$relogin"
                    val now = System.currentTimeMillis()
                    sentCards.entries.removeIf { now - it.value > CARD_REPEAT_MS }
                    when {
                        signedIn && !relogin -> JSONObject().put("already_logged_in", true)
                            .put("note", "The $label account is already connected to Orbit. To use it as a model, check orbit_models list " +
                                "for a configuration with provider ${provider.type.name}; if there is none, request one with orbit_models " +
                                "request_create provider=${provider.type.name} (leave endpoint and models out). If using it fails saying the sign-in " +
                                "is no longer valid or must be redone, call again with relogin=true; if it only gives an HTTP code or says to try " +
                                "again later, retry later first.")
                        sentCards.putIfAbsent(key, now) != null -> JSONObject().put("already_sent", true)
                            .put("note", "The $label login card is already in the chat above. Do not send another. End this turn now.")
                        else -> JSONObject().put("card_sent", true)
                            .put("note", "A $label account " + (if (relogin) "sign-in-again" else "login") +
                                " card is now in the chat. The user signs in whenever they like; you get a " +
                                "hidden note once it is done, and nothing if they skip it. End this turn now.")
                            .put(com.ai.assistance.operit.features.orbit.OrbitChatCards.KEY,
                                com.ai.assistance.operit.features.orbit.OrbitChatCards.accountLogin(orbit.id, caller.orEmpty(), id, relogin))
                    }
                }
                "request_chatgpt_login" -> {
                    requireUserChat("The login card")
                    val signedIn = com.ai.assistance.operit.data.preferences.CodexAuthPreferences
                        .getInstance(context).currentState() != null
                    val relogin = signedIn && arg("relogin").equals("true", ignoreCase = true)
                    val key = "${caller.orEmpty()}|chatgpt_login|$relogin"
                    val now = System.currentTimeMillis()
                    sentCards.entries.removeIf { now - it.value > CARD_REPEAT_MS }
                    when {
                        signedIn && !relogin -> JSONObject().put("already_logged_in", true)
                            .put("note", "The user is already signed in to ChatGPT through Orbit; go ahead with what needed it. If using it fails " +
                                "saying the sign-in is no longer valid or must be redone, call again with relogin=true; if it only gives an " +
                                "HTTP code or says to try again later, retry later first.")
                        sentCards.putIfAbsent(key, now) != null -> JSONObject().put("already_sent", true)
                            .put("note", "The login card is already in the chat above. Do not send another. End this turn now.")
                        else -> JSONObject().put("card_sent", true)
                            .put("note", "A ChatGPT " + (if (relogin) "sign-in-again" else "login") +
                                " card is now in the chat. The user signs in whenever they like; you get a " +
                                "hidden note once it is done, and nothing if they skip it. End this turn now.")
                            .put(com.ai.assistance.operit.features.orbit.OrbitChatCards.KEY,
                                com.ai.assistance.operit.features.orbit.OrbitChatCards.chatGptLogin(orbit.id, caller.orEmpty(), now, relogin))
                    }
                }
                "request_login", "request_new_password", "request_api_key", "request_oauth", "request_update", "request_totp" -> {
                    requireUserChat("The secure entry card")
                    val chatId = caller.orEmpty()
                    val request = if (arg("action") == "request_update") {
                        val e = entry()
                        check(e.kind == OrbitVault.LOGIN || e.kind == OrbitVault.API_KEY) {
                            if (e.kind == OrbitVault.TOTP) "A two-step key cannot be updated; use request_totp so the user adds it again"
                            else "An OAuth login cannot be updated; use request_oauth to connect it again"
                        }
                        // A package's key keeps its variable and stays out of the terminal.
                        val envName = if (e.packageName.isNotEmpty()) e.slot
                            else arg("env_name").uppercase().ifEmpty { e.envName.ifEmpty { e.slot } }
                                .ifEmpty { OrbitVault.defaultEnvName(e) }
                        require(envName.matches(OrbitVault.ENV_NAME)) {
                            "env_name must be a shell variable name in capitals, such as GITHUB_TOKEN"
                        }
                        // The user name stays out of the chat; the sheet reads it from the vault.
                        OrbitVault.Request(orbit.id, chatId, e.kind, e.site,
                            if (e.kind == OrbitVault.LOGIN) "https://${e.site}" else "", "", e.apiHosts, e.placement,
                            requestedAt = System.currentTimeMillis(), envName = envName,
                            envReason = if (e.packageName.isNotEmpty()) "" else arg("env_reason").take(200), updateId = e.id,
                            packageName = e.packageName)
                    } else if (arg("action") == "request_totp") {
                        // The name the card shows and the key is saved under; the user can change it there.
                        // Left out, the user fills it in or the QR code names the site.
                        val name = arg("provider").ifEmpty { OrbitVault.httpsHost(arg("page_url")).orEmpty() }.take(60)
                        // The setup page's site is offered as the key's linked site; the user sees it on the card.
                        val page = arg("page_url").takeIf { OrbitVault.httpsHost(it) != null }.orEmpty()
                        OrbitVault.Request(orbit.id, chatId, OrbitVault.TOTP, name, page, arg("username_hint").take(200),
                            emptyList(), "", requestedAt = System.currentTimeMillis())
                    } else if (arg("action") == "request_oauth") {
                        require(arg("oauth_flow").ifEmpty { "authorization_code_pkce" } == "authorization_code_pkce" &&
                            arg("client_auth").ifEmpty { "none" } == "none" && arg("client_secret").isEmpty()) {
                            OrbitOAuthProtocol.UNSUPPORTED
                        }
                        val provider = arg("provider").take(60)
                        require(provider.isNotEmpty()) { "Missing provider" }
                        OrbitVault.Request(orbit.id, chatId, OrbitVault.OAUTH, provider, "", "",
                            arg("api_hosts").split(',', ' ', '\n').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct(),
                            "bearer", requestedAt = System.currentTimeMillis(), authorizationUrl = arg("authorization_url"),
                            tokenUrl = arg("token_url"), clientId = arg("client_id"), scope = arg("scope"))
                            .also { OrbitOAuthProtocol.validate(it) }
                    } else if (arg("action") != "request_api_key") {
                        val url = arg("page_url")
                        val host = OrbitVault.httpsHost(url) ?: error("page_url must be an https address")
                        val fresh = arg("action") == "request_new_password"
                        OrbitVault.Request(orbit.id, chatId, OrbitVault.LOGIN, host, url, arg("username_hint").take(200), emptyList(), "",
                            newPassword = fresh, requestedAt = if (fresh) System.currentTimeMillis() else 0)
                    } else {
                        val provider = arg("provider").take(60)
                        require(provider.isNotEmpty()) { "Missing provider" }
                        val packageName = arg("package_name")
                        val envName = arg("env_name").uppercase()
                        if (packageName.isNotEmpty()) checkPackageEnv(context, packageName, envName)
                        val hosts = arg("api_hosts").split(',', ' ', '\n').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
                        require(packageName.isEmpty() || hosts.isEmpty()) {
                            "A package key is only for that package; leave out api_hosts with package_name"
                        }
                        require((hosts.isNotEmpty() || envName.isNotEmpty()) && hosts.size <= 5 &&
                            hosts.all { it.matches(Regex("[a-z0-9.-]{3,120}")) && it.contains('.') }) {
                            "api_hosts must list 1-5 host names (it may be left out only with env_name or package_name)"
                        }
                        val placement = arg("placement").ifEmpty { "bearer" }
                        require(placement == "bearer" || placement.matches(Regex("(header|query):[A-Za-z0-9_-]{1,60}"))) {
                            "placement must be bearer, header:<name> or query:<name>"
                        }
                        require(!placement.equals("header:host", true)) { "The key cannot go in the Host header" }
                        if (envName.isNotEmpty() && packageName.isEmpty()) {
                            require(envName.matches(OrbitVault.ENV_NAME)) {
                                "env_name must be a shell variable name in capitals, such as ALIYUN_ACCESS_KEY_SECRET"
                            }
                            require(arg("env_reason").isNotEmpty()) {
                                "env_reason is required with env_name: one line telling the user why the proxy is not enough"
                            }
                        }
                        OrbitVault.Request(orbit.id, chatId, OrbitVault.API_KEY, provider, "", "", hosts, placement,
                            envName = envName,
                            envReason = if (envName.isEmpty() || packageName.isNotEmpty()) "" else arg("env_reason").take(200),
                            packageName = packageName)
                    }
                    // A key card asked again with other hosts or placement corrects the first one, so it is a new card.
                    val key = listOf(chatId, request.kind, request.newPassword, request.site.lowercase(),
                        request.apiHosts.sorted().joinToString(","), request.placement, request.envName,
                        request.authorizationUrl, request.tokenUrl, request.clientId, request.scope, request.updateId,
                        request.packageName, if (request.kind == OrbitVault.TOTP) request.usernameHint else "").joinToString("|")
                    val now = System.currentTimeMillis()
                    sentCards.entries.removeIf { now - it.value > CARD_REPEAT_MS }
                    // A two-step card already filled in is done; adding another key gets a fresh card.
                    if (request.kind == OrbitVault.TOTP) sentCards[key]?.let { sent ->
                        // A two-step card is remembered by its own time, which its saved entry carries.
                        if (OrbitVault.entries(context, orbit.id).any { it.kind == OrbitVault.TOTP && it.card == sent })
                            sentCards.remove(key, sent)
                    }
                    // The card goes into the chat and the turn moves on; a save sends a hidden note.
                    if (sentCards.putIfAbsent(key, if (request.kind == OrbitVault.TOTP) request.requestedAt else now) != null) {
                        JSONObject().put("already_sent", true).put("site", request.site)
                            .put("note", "This card is already in the chat above. Do not send another; " +
                                "the user fills that one in whenever they like. End this turn now.")
                    } else JSONObject().put("card_sent", true).put("site", request.site)
                        .apply { if (request.kind == OrbitVault.OAUTH) put("redirect_uri", OrbitOAuth.redirectUri(context)) }
                        .put("note", "A secure card is now in the chat. The user fills it in or authorizes in their browser whenever they like; " +
                            "you get a hidden note once it is saved, and nothing if they skip it. End this turn now. " +
                            "Do not ask for the value in chat and do not send another card for this site.")
                        .put(com.ai.assistance.operit.features.orbit.OrbitChatCards.KEY,
                            com.ai.assistance.operit.features.orbit.OrbitChatCards.vault(request))
                }
                "list" -> {
                    val domain = arg("domain").lowercase()
                    // A two-step key is named for the site ("GitHub"), so github.com finds it too.
                    val domainName = domain.removePrefix("www.").substringBeforeLast('.').substringAfterLast('.')
                    val found = OrbitVault.entries(context, orbit.id)
                        .filter { domain.isEmpty() || it.site.contains(domain, ignoreCase = true) || it.apiHosts.any { h -> h.contains(domain) } ||
                            it.kind == OrbitVault.TOTP && domainName.length >= 2 && it.site.replace(" ", "").contains(domainName, ignoreCase = true) }
                    // An imported password manager can hold thousands of logins; the newest are listed.
                    val shown = if (found.size > LIST_LIMIT) found.sortedByDescending { it.savedAt }.take(LIST_LIMIT) else found
                    val list = JSONArray(shown
                        .map {
                            JSONObject().put("credential_id", it.id).put("kind", it.kind).put("site", it.site)
                                .put("fields", JSONArray(when (it.kind) {
                                    OrbitVault.LOGIN -> listOf("username", "password")
                                    OrbitVault.OAUTH -> listOf("oauth_login")
                                    OrbitVault.TOTP -> listOf("totp_code")
                                    // Signs by itself when a page asks; see use_passkey.
                                    OrbitVault.PASSKEY -> listOf("passkey")
                                    else -> listOf("api_key")
                                }))
                                .put("username", OrbitVault.masked(it.username))
                                .apply { if (it.appPackage.isNotEmpty()) put("app", it.appPackage) }
                                .apply { if (it.kind == OrbitVault.API_KEY || it.kind == OrbitVault.OAUTH)
                                    put("api_hosts", JSONArray(it.apiHosts)).put("placement", it.placement) }
                                .apply { if (it.kind == OrbitVault.TOTP) {
                                    put("linked_sites", JSONArray(it.apiHosts))
                                    com.ai.assistance.operit.features.orbit.OrbitTotp.decodeParams(it.placement).digits
                                        .let { d -> if (d != 6) put("digits", d) }
                                    if (it.pinned) put("pinned", true)
                                } }
                                .apply { it.oauth?.let { auth ->
                                    put("expires_at", auth.expiresAt).put("scope", auth.scope)
                                        .put("can_refresh", auth.refreshToken.isNotEmpty())
                                } }
                                .apply { if (it.envName.isNotEmpty()) put("env_name", it.envName) }
                                .apply { if (it.packageName.isNotEmpty()) put("package_name", it.packageName).put("package_env", it.slot) }
                                // A password set from a new-password card, which the site may not have taken yet.
                                .apply { if (it.kind == OrbitVault.LOGIN && it.card != 0L) put("new_password", true) }
                                // The user's own login, two-step key or passkey, which they have not let Orbit use.
                                .apply { if (!OrbitVault.usableByOrbit(it)) {
                                    if (caller != null && com.ai.assistance.operit.features.orbit.OrbitPasskeyGrants.allowedOnce(orbit.id, caller, it))
                                        put("allowed_for_one_sign_in", true)
                                    else put("needs_user_permission", true)
                                } }
                                .put("saved_at", it.savedAt)
                        })
                    if (found.size <= LIST_LIMIT) list
                    else JSONObject().put("credentials", list).put("total", found.size)
                        .put("note", "Only the newest $LIST_LIMIT of ${found.size} are listed; pass domain to find a site.")
                }
                "fill" -> {
                    if (arg("field") == "totp_code") return@runBlockingIoPreservingToolRuntimeContext fillTotp(
                        context, orbit.id, arg("credential_id"), arg("ref").ifEmpty { null }, arg("submit") == "true", inSubagent(), ::askToUse)
                    val e = entry()
                    check(e.kind == OrbitVault.LOGIN) { "fill only works with a saved login" }
                    check(e.appPackage.isEmpty()) { "This login is for the app ${e.appPackage}, not a website, so it cannot be typed into a page" }
                    if (!OrbitVault.usableByOrbit(e)) return@runBlockingIoPreservingToolRuntimeContext ToolResult(NAME, true, StringResultData(askToUse(e).toString()))
                    val subagent = inSubagent()
                    val value = when (arg("field")) {
                        "username" -> e.username.ifEmpty { error("No user name was saved for this login") }
                        // Once typed, a password stays in the page, where later page reads, screenshots and
                        // saved files can carry it; a subagent may run on another model provider.
                        "password" -> if (subagent) error("A subagent cannot type a saved password. Call " +
                            "orbit_browser_handoff on this page so the user signs in here, then go on. If you cannot, " +
                            "stop and put at the top of your final result that this site (credential_id ${e.id}, " +
                            "${e.site}) needs signing in, with the sign-in page's URL and the page and step to go on " +
                            "from: the main agent signs in in this Orbit's browser, whose sign-in is usually shared " +
                            "with your tabs, so the page can be reopened and checked after.")
                            else e.secret
                        else -> error("field must be username or password")
                    }
                    val ref = arg("ref").ifEmpty { error("fill needs ref: the input box's ref from a browser snapshot of the login page") }
                    com.ai.assistance.operit.features.orbit.OrbitVaultUsage.record(context, orbit.id, e,
                        if (subagent) com.ai.assistance.operit.features.orbit.OrbitVaultUsage.SUBAGENT
                        else com.ai.assistance.operit.features.orbit.OrbitVaultUsage.BROWSER)
                    return@runBlockingIoPreservingToolRuntimeContext ToolGetter.getBrowserSessionTools(context)
                        .typeVaultValue(NAME, ref, value, e.site, arg("submit") == "true", password = arg("field") == "password")
                        .also { if (it.success) lastLogin[orbit.id] = Triple(e.site, e.username, System.currentTimeMillis()) }
                }
                "http_request" -> {
                    val e = OrbitVault.forHttp(context, orbit.id, arg("credential_id"))
                    com.ai.assistance.operit.features.orbit.OrbitVaultUsage.record(context, orbit.id, e,
                        if (inSubagent()) com.ai.assistance.operit.features.orbit.OrbitVaultUsage.SUBAGENT
                        else com.ai.assistance.operit.features.orbit.OrbitVaultUsage.ORBIT)
                    fun send(saved: OrbitVault.Entry) =
                        request(saved, arg("url"), arg("method").ifEmpty { "GET" }.uppercase(), arg("headers"), args["body"])
                    val response = send(e)
                    // Retry only a definite authentication rejection, once; never a transport failure.
                    if (response.optInt("status") == 401 && e.kind == OrbitVault.OAUTH &&
                        !e.oauth?.refreshToken.isNullOrEmpty()) {
                        send(OrbitVault.forHttp(context, orbit.id, e.id, rejectedToken = e.secret))
                    } else response
                }
                "totp_code" -> {
                    val e = entry()
                    check(e.kind == OrbitVault.TOTP) { "totp_code only works with a saved two-step key (kind totp); see list" }
                    if (!OrbitVault.usableByOrbit(e)) return@runBlockingIoPreservingToolRuntimeContext ToolResult(NAME, true, StringResultData(askToUse(e).toString()))
                    com.ai.assistance.operit.features.orbit.OrbitVaultUsage.record(context, orbit.id, e,
                        if (inSubagent()) com.ai.assistance.operit.features.orbit.OrbitVaultUsage.SUBAGENT
                        else com.ai.assistance.operit.features.orbit.OrbitVaultUsage.ORBIT)
                    val (code, left) = OrbitVault.totpCode(e)
                    JSONObject().put("credential_id", e.id).put("site", e.site).put("code", code)
                        .put("expires_in_seconds", left)
                        .put("note", if (left < 5) "This code is about to change; wait $left s and call totp_code again."
                            else "Type it in now; it changes in $left s. Do not save it to memory or files.")
                }
                "terminal" -> terminal(context, orbit.id, entry())
                "use_passkey" -> {
                    val e = entry()
                    check(e.kind == OrbitVault.PASSKEY) { "use_passkey only works with a saved passkey (kind passkey); see list" }
                    val chat = checkNotNull(caller) { "This is not an Orbit chat" }
                    val always = OrbitVault.usableByOrbit(e)
                    val confirmed = com.ai.assistance.operit.features.orbit.OrbitPasskeyGrants.allowedOnce(orbit.id, chat, e)
                    if (!confirmed && (!always || arg("user_check").equals("true", ignoreCase = true))) {
                        // Nothing is signed in with there until the user says yes, which picks this account.
                        com.ai.assistance.operit.features.orbit.OrbitPasskeyGrants.unpick(orbit.id, chat, e.site)
                        return@runBlockingIoPreservingToolRuntimeContext ToolResult(NAME, true, StringResultData(askToUse(e).toString()))
                    }
                    com.ai.assistance.operit.features.orbit.OrbitPasskeyGrants.pick(orbit.id, chat, e)
                    JSONObject().put("credential_id", e.id).put("site", e.site).put("ready", true)
                        .put("note", "Now press the site's passkey sign-in button in the browser; the app signs with this passkey by " +
                            "itself and nothing is typed. The Passkey line of the next browser result says what happened." +
                            if (always) "" else " The user allowed one sign-in only.")
                }
                "show_totp" -> {
                    requireUserChat("The verification code card")
                    val e = entry()
                    check(e.kind == OrbitVault.TOTP) { "show_totp only works with a saved two-step key (kind totp); see list" }
                    JSONObject().put("card_sent", true).put("site", e.site)
                        .put("note", "A verification code card is now in the chat. The user checks their fingerprint on it to see " +
                            "the live code and copy it. Do not write the code in your reply.")
                        .put(com.ai.assistance.operit.features.orbit.OrbitChatCards.KEY,
                            com.ai.assistance.operit.features.orbit.OrbitChatCards.totpCode(orbit.id, e.id, e.site))
                }
                "env" -> {
                    val e = entry()
                    check(e.kind == OrbitVault.API_KEY || e.kind == OrbitVault.LOGIN) { "env only works with a saved API key or login" }
                    if (e.envName.isEmpty() || e.secret.length < OrbitVault.MIN_ENV_SECRET) {
                        // A subagent cannot type a password or put up a card, so it hands those over instead.
                        val subagent = inSubagent()
                        val login = e.kind == OrbitVault.LOGIN
                        val other = when {
                            !login -> "Use http_request or terminal (the proxy); if those cannot do it, "
                            subagent -> ""
                            else -> "Use fill in the browser; if a script really needs it, "
                        }
                        val ask = if (subagent) "stop here and put at the top of your final result what you needed " +
                            "(this credential_id, the page or script it is for); the main agent signs in or asks the user."
                            else "ask with request_update (credential_id, env_name, env_reason), or tell the user."
                        error(if (e.envName.isEmpty()) "The user has not allowed this in the terminal. $other$ask"
                            else "This value is too short to be masked in output, so it cannot be loaded into the terminal. " +
                                if (subagent) "$other$ask" else "Use fill, http_request or terminal instead, or tell the user.")
                    }
                    // Asked only once it could really be loaded, so a yes is not given for nothing.
                    if (!OrbitVault.usableByOrbit(e)) return@runBlockingIoPreservingToolRuntimeContext ToolResult(NAME, true, StringResultData(askToUse(e).toString()))
                    JSONObject().put("credential_id", e.id).put("site", e.site).put("env_name", e.envName)
                        .apply { if (e.kind == OrbitVault.LOGIN) put("username_env", "${e.envName}_USERNAME") }
                        .put("command", com.ai.assistance.operit.features.orbit.OrbitVaultBroker.envCommand(context, orbit.id, e))
                        .put("note", "Run command in the same terminal command as your script, e.g. `<command> && python " +
                            "script.py`; the value is then in \$${e.envName}" +
                            (if (e.kind == OrbitVault.LOGIN) " and the user name in \$${e.envName}_USERNAME" else "") +
                            ". Never echo, print or write it to a file or memory, " +
                            "and do not pass its value as a command-line argument. If the command says the surrogate is out of " +
                            "date or cannot connect, call env again.")
                }
                "delete" -> {
                    check(!inSubagent()) {
                        "Deleting a vault entry is left to the main Orbit chat; a subagent cannot do it. " +
                            "Say in your result which entry should go and why."
                    }
                    val id = arg("credential_id").ifEmpty { error("delete needs credential_id; get it from list") }
                    val e = OrbitVault.entries(context, orbit.id).firstOrNull { it.id == id }
                    // Losing a two-step key can lock the user out of the site, so only the user deletes one.
                    if (e?.kind == OrbitVault.TOTP) {
                        requireUserChat("Deleting a two-step key")
                        return@runBlockingIoPreservingToolRuntimeContext ToolResult(NAME, true, StringResultData(
                            JSONObject().put("card_sent", true).put("credential_id", id).put("site", e.site)
                                .put("deleted", false)
                                .put("note", "A card asking the user to confirm is now in the chat; the key is deleted only if " +
                                    "they confirm there, and you hear nothing either way. Remind them to turn two-step " +
                                    "verification off (or move it) on the site first, or they may not be able to sign in.")
                                .put(com.ai.assistance.operit.features.orbit.OrbitChatCards.KEY,
                                    com.ai.assistance.operit.features.orbit.OrbitChatCards.totpDelete(orbit.id, e.id,
                                        e.site + (e.username.takeIf { it.isNotBlank() }?.let { " · " + OrbitVault.masked(it) } ?: "")))
                                .toString()))
                    }
                    // A login the user saved themselves is theirs to delete.
                    if (e != null && (e.kind == OrbitVault.PASSKEY || e.kind == OrbitVault.LOGIN && e.source == OrbitVault.SOURCE_USER)) error(
                        "The user saved this ${if (e.kind == OrbitVault.PASSKEY) "passkey" else "login"} themselves, so only they " +
                            "can delete it: in the vault, on its page.")
                    // A two-step key that turned up meanwhile (a restore) still goes only through the user's card.
                    val deleted = OrbitVault.delete(context, orbit.id, id) {
                        it.kind != OrbitVault.TOTP && it.kind != OrbitVault.PASSKEY &&
                            !(it.kind == OrbitVault.LOGIN && it.source == OrbitVault.SOURCE_USER)
                    }
                    JSONObject().put("credential_id", id).put("deleted", deleted)
                        .apply { e?.let { put("kind", it.kind).put("site", it.site) } }
                        .apply { if (!deleted) put("note", "No vault entry with that credential_id; nothing was deleted. Use list.") }
                }
                else -> error("Unknown action \"${arg("action")}\". Use request_login, request_new_password, request_api_key, request_oauth, request_update, request_totp, request_chatgpt_login, request_account_login, list, fill, totp_code, show_totp, use_passkey, http_request, terminal, env or delete.")
            }
            ToolResult(NAME, true, StringResultData(result.toString()))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult(NAME, false, StringResultData(""), error = e.message ?: e.toString())
        }
    }

    /**
     * Fills the current code of a two-step key into the open page: the one asked for, or the one
     * linked to the page's site (the account whose password Orbit just filled first). The code is
     * worked out right before typing, after waiting out one about to change, and never returned. For
     * a key the user has not let Orbit use, the result is that of [askToUse] and nothing is filled.
     */
    private suspend fun fillTotp(context: Context, orbitId: String, id: String, ref: String?, submit: Boolean,
        subagent: Boolean, askToUse: suspend (OrbitVault.Entry) -> JSONObject): ToolResult {
        val browser = ToolGetter.getBrowserSessionTools(context)
        val all = OrbitVault.entries(context, orbitId).filter { it.kind == OrbitVault.TOTP }
        val entry = if (id.isNotEmpty()) {
            val e = all.firstOrNull { it.id == id } ?: error("No two-step key with that credential_id; use list")
            check(e.apiHosts.isNotEmpty()) {
                "This two-step key is not linked to any site, so its code cannot be filled for you. Use totp_code and type " +
                    "it, or ask the user to add the site under 两步验证 → edit this key → sites."
            }
            e
        } else {
            val host = browser.currentHttpsHost() ?: error("Open the site's verification page over https first, and wait for it to load.")
            val linked = all.filter { e -> e.apiHosts.any { OrbitVault.matchesHost(host, it) } }
            // The account whose password was just filled on this site, if it is one of them.
            val recent = lastLogin[orbitId]?.takeIf { (site, _, at) ->
                System.currentTimeMillis() - at < 30 * 60_000L && OrbitVault.matchesHost(host, site)
            }?.second
            val narrowed = if (linked.size > 1 && recent != null) linked.filter { it.username == recent }.ifEmpty { linked } else linked
            when {
                narrowed.isEmpty() -> error("No two-step key is linked to $host. If list shows one for this site, use " +
                    "totp_code with its credential_id and type the code; if there is none, see the notes on two-step keys.")
                narrowed.size > 1 -> error("Several two-step keys are linked to $host: " + narrowed.joinToString("; ") {
                    "credential_id ${it.id} (${it.site}" + (OrbitVault.masked(it.username).takeIf { u -> u.isNotEmpty() }
                        ?.let { u -> ", $u" } ?: "") + ")"
                } + ". Ask the user which account this is, then call again with its credential_id.")
                else -> narrowed.single()
            }
        }
        if (!OrbitVault.usableByOrbit(entry)) return ToolResult(NAME, true, StringResultData(askToUse(entry).toString()))
        com.ai.assistance.operit.features.orbit.OrbitVaultUsage.record(context, orbitId, entry,
            if (subagent) com.ai.assistance.operit.features.orbit.OrbitVaultUsage.SUBAGENT
            else com.ai.assistance.operit.features.orbit.OrbitVaultUsage.BROWSER)
        // A code about to change could expire before the site checks it; the next one is a few seconds away.
        val (_, left) = OrbitVault.totpCode(entry)
        if (left < 5) kotlinx.coroutines.delay(left * 1000L + 300)
        return browser.typeVaultTotp(NAME, ref, entry.apiHosts, submit) {
            // The wait above, or one for the user to hand the browser back, may have been long: the
            // user can have edited the key or stopped Orbit from using it meanwhile.
            val now = kotlinx.coroutines.runBlocking { OrbitVault.entries(context, orbitId) }.firstOrNull { it.id == entry.id }
            check(now != null && now.savedAt == entry.savedAt && OrbitVault.usableByOrbit(now)) {
                "The two-step key was changed, or the user stopped you from using it, so nothing was filled. Use list to see it as it is now."
            }
            OrbitVault.totpCode(now).first
        }
    }

    private fun noHosts(e: OrbitVault.Entry) =
        if (e.packageName.isNotEmpty()) "This key was saved for the tool package ${e.packageName}; use that package's tools"
        else "This key was saved without API hosts, so it only works through env"

    /**
     * A package key card must name a package Orbit can use and a variable it reads: one it declares
     * when it declares any (some packages read variables they never list).
     */
    private fun checkPackageEnv(context: Context, packageName: String, envName: String) {
        require(packageName.matches(OrbitVault.PACKAGE_NAME)) { "package_name is not a package name" }
        require(envName.matches(OrbitVault.ENV_NAME)) {
            "With package_name, env_name must be the variable the package reads, in capitals, such as TAVILY_API_KEY"
        }
        val manager = com.ai.assistance.operit.core.tools.packTool.PackageManager.getInstance(
            context, AIToolHandler.getInstance(context))
        val pkg = manager.getAvailablePackages()[packageName]
            ?: error("No tool package named $packageName; see orbit_packages list")
        val declared = pkg.env.map { it.name.trim() }.filter { it.isNotEmpty() }
        require(declared.isEmpty() || envName in declared) {
            "$packageName reads ${declared.joinToString()}; use one of these as env_name"
        }
    }

    private val client by lazy {
        // Redirects could carry a key in the query to another host, so they are reported, not followed.
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).build()
    }

    /** A surrogate and the loopback proxy for using an API key from terminal scripts; see [OrbitVaultBroker]. */
    private fun terminal(context: Context, orbitId: String, e: OrbitVault.Entry): JSONObject {
        check(e.kind == OrbitVault.API_KEY) { "terminal only works with a saved API key; OAuth uses http_request and logins use fill" }
        check(e.packageName.isEmpty()) { noHosts(e) }
        check(e.apiHosts.isNotEmpty()) { noHosts(e) }
        val base = com.ai.assistance.operit.features.orbit.OrbitVaultBroker.base(context)
        val surrogate = com.ai.assistance.operit.features.orbit.OrbitVaultBroker.surrogate(context, orbitId, e)
        val host = e.apiHosts.first()
        val curl = when {
            e.placement == "bearer" -> "curl -sS -H \"Authorization: Bearer $surrogate\" \"${base}$host/\""
            e.placement.startsWith("header:") -> "curl -sS -H \"${e.placement.removePrefix("header:")}: $surrogate\" \"${base}$host/\""
            else -> "curl -sS \"${base}$host/?${e.placement.removePrefix("query:")}=$surrogate\""
        }
        return JSONObject().put("credential_id", e.id).put("site", e.site)
            .put("proxy_base", base).put("surrogate", surrogate)
            .put("api_hosts", JSONArray(e.apiHosts)).put("placement", e.placement)
            .put("example", curl)
            .put("note", "Put the surrogate where the key goes (placement ${e.placement}) and send the request to " +
                "proxy_base + host + path instead of https://host/path. Only these hosts are allowed: " +
                "${e.apiHosts.joinToString()}. The proxy swaps in the real key as the request leaves and masks it in the " +
                "response; redirects are passed back, not followed. Send bodies with a Content-Length. If the proxy " +
                "cannot be reached or says the surrogate is out of date, call terminal again.")
    }

    /**
     * Any failure after the credential goes into the request (an invalid header value, a network
     * error) can quote it, so the message is masked before it leaves here.
     */
    private fun request(e: OrbitVault.Entry, url: String, method: String, headers: String, body: String?): JSONObject {
        val secrets = listOf(e.secret, e.oauth?.refreshToken.orEmpty())
        return try {
            sendRequest(e, url, method, headers, body)
        } catch (x: kotlinx.coroutines.CancellationException) {
            throw x
        } catch (x: Exception) {
            throw IllegalStateException(OrbitVault.redact(x.message ?: x.javaClass.simpleName, secrets, 300))
        }
    }

    private fun sendRequest(e: OrbitVault.Entry, url: String, method: String, headers: String, body: String?): JSONObject {
        check(e.kind == OrbitVault.API_KEY || e.kind == OrbitVault.OAUTH) { "http_request only works with a saved API key or OAuth login" }
        check(e.packageName.isEmpty()) { noHosts(e) }
        check(e.apiHosts.isNotEmpty()) { noHosts(e) }
        require(method in setOf("GET", "POST", "PUT", "PATCH", "DELETE")) { "Unsupported method $method; use GET, POST, PUT, PATCH or DELETE" }
        var parsed = url.toHttpUrlOrNull() ?: error("url \"${url.take(200)}\" is not a valid https address")
        require(parsed.isHttps) { "url must be https" }
        require(OrbitVault.permitsApiHost(e.kind, parsed.host, e.apiHosts)) { "This credential may only be sent to ${e.apiHosts.joinToString()}" }
        val builder = Request.Builder()
        var contentType = "application/json"
        if (headers.isNotBlank()) {
            val obj = runCatching { JSONObject(headers) }.getOrElse { error("headers must be a JSON object such as {\"Accept\":\"application/json\"}") }
            obj.keys().forEach { name ->
                val value = obj.getString(name)
                // The key may only go to the url's host; a different Host header could route it elsewhere.
                require(!name.trim().equals("host", true)) { "The Host header cannot be set; put the host in url" }
                if (name.equals("content-type", true)) contentType = value else builder.header(name, value)
            }
        }
        when {
            e.placement == "bearer" || e.placement.startsWith("header:") -> {
                val header = if (e.placement == "bearer") "Authorization" else e.placement.removePrefix("header:")
                // A key saved before this was refused still never sets where the request goes.
                require(!header.trim().equals("host", true)) { "The key cannot go in the Host header; ask the user to save it again with request_update" }
                // OkHttp's message for a bad value quotes the value itself, so it is not passed on.
                runCatching { builder.header(header, if (e.placement == "bearer") "Bearer ${e.secret}" else e.secret) }
                    .onFailure {
                        error("The saved key cannot be put in the $header header: it holds a line break or other characters " +
                            "a header cannot carry. Ask the user to save it again with request_update.")
                    }
            }
            e.placement.startsWith("query:") -> parsed = parsed.newBuilder().setQueryParameter(e.placement.removePrefix("query:"), e.secret).build()
        }
        val requestBody = if (method == "GET" || method == "DELETE" && body.isNullOrEmpty()) null
            else (body ?: "").toRequestBody(contentType.toMediaTypeOrNull())
        client.newCall(builder.url(parsed).method(method, requestBody).build()).execute().use { response ->
            // Only the start is ever shown, so a huge reply is not read whole into memory.
            val (text, cut) = response.body?.let { body ->
                val source = body.source()
                source.request(MAX_READ_BYTES + 1L)
                val bytes = source.buffer.readByteArray(minOf(source.buffer.size, MAX_READ_BYTES + 1L))
                val charset = body.contentType()?.charset() ?: Charsets.UTF_8
                String(bytes, 0, minOf(bytes.size, MAX_READ_BYTES), charset) to (bytes.size > MAX_READ_BYTES)
            } ?: ("" to false)
            val secrets = listOf(e.secret, e.oauth?.refreshToken.orEmpty())
            val code = response.code
            val next = when {
                code in 200..299 -> "The request worked."
                (code == 401 || code == 403) && e.kind == OrbitVault.OAUTH ->
                    "The service refused this OAuth login. Check the API and scope. If expired or revoked, use request_oauth to reconnect."
                code == 401 || code == 403 -> "The service refused the key. First check the url is the right API and placement " +
                    "(${e.placement}) matches the service docs; if those are right, the key itself may be wrong or lack access. " +
                    "A wrong placement can only be fixed with a new request_api_key card."
                code in 300..399 -> "The service redirected; redirects are not followed so the key is not sent elsewhere. Call the redirect url directly if it is on an allowed host."
                code == 429 -> "Rate limited; wait before trying again."
                code >= 500 -> "The service had an error; try again later."
                else -> "The service rejected the request; read body for the reason."
            }
            val redactor = OrbitVault.redactor(secrets)
            return JSONObject().put("status", code).put("http_ok", code in 200..299)
                .put("placement", e.placement).put("host", parsed.host).put("next_step", next)
                .put("content_type", redactor.redact(response.header("Content-Type").orEmpty()))
                .apply { response.header("Location")?.let { put("redirect", redactor.redact(it)) } }
                .put("body", redactor.redact(text, MAX_RESPONSE))
                .put("truncated", cut || text.length > MAX_RESPONSE)
                .apply { if (cut) put("body_chars", "more than ${text.length}") else if (text.length > MAX_RESPONSE) put("body_chars", text.length) }
        }
    }
}
