package init

import neton.core.component.NetonContext
import neton.core.http.RouteSelector
import neton.core.http.routeLifecycle
import neton.logging.LoggerFactory
import neton.redis.RedisClient
import logic.SocialUserLogic
import port.AccountIdentityAdapter
import impl.BuiltinAccountIdentityAdapter
import neton.security.jwt.JwtAuthenticator

import logic.*

// MANIFEST-P3 + MEMBER-IDENTITY-ADAPTER(M1): 手写 runtime bootstrap。
// member 不再直接依赖 privchat —— 身份后端走 AccountIdentityAdapter:
//   默认 bindIfAbsent(BuiltinAccountIdentityAdapter)(内置,M1 下 auth unsupported);
//   privchat 模式由 module-privchat 的 PrivchatMemberIdentityAdapter override(M2)。
object AccountRuntimeBootstrap {
    fun initialize(ctx: NetonContext) {
        val loggerFactory = ctx.get(LoggerFactory::class)
        val appFileLogic = ctx.get(logic.FileUploadLogic::class)

        // 身份后端 adapter:默认内置(自托管账号,本地建号+复用应用 JwtAuthenticator 签 token);
        // privchat 模式下 module-privchat 已 bind override → bindIfAbsent 保留它。
        val jwt = ctx.get(JwtAuthenticator::class)
        val db = ctx.get(neton.database.api.DbContext::class)
        val revocation = ctx.get(security.SessionRevocation::class)
        ctx.bindIfAbsent(AccountIdentityAdapter::class,
            BuiltinAccountIdentityAdapter(jwt = jwt, db = db, revocation = revocation,
                log = loggerFactory.get("auth.account")))
        val identityAdapter = ctx.get(AccountIdentityAdapter::class)
        // 公开资料批量读取：默认读本库 account_users；资料真源在别处的产品 / 适配器先绑定即可覆盖。
        ctx.bindIfAbsent(port.AccountProfileReader::class, impl.AccountTableProfileReader(db))
        // 账号域登记：/app、/manage 只接受 realm=account 的令牌（或外部统一令牌）。
        // 登记表由 system 的安全装配创建；没有它说明 system 未装配，鉴权本身就不存在。
        ctx.get(security.TokenRealmRegistry::class).register(security.AccountTokenRealm(adapter = { identityAdapter }, revocation = revocation))

        // 跨模块依赖（nullable: 对应模块未装配时降级）
        val redis = ctx.getOrNull(RedisClient::class)
        val socialUserLogic = ctx.getOrNull(SocialUserLogic::class)

        val accountLogic = ctx.get(AccountLogic::class)
        // 注册策略：产品装配层在代码里绑定的优先（privchat 从自己的 conf 读）；没人绑定时读
        // account 自己的 config/account.conf [auth]；都没有用默认（仅 PHONE_SMS）。
        AccountAuthPolicyConfig.load(ctx)?.let { ctx.bindIfAbsent(port.AccountAuthPolicy::class, it) }
        val authPolicy = ctx.getOrNull(port.AccountAuthPolicy::class) ?: port.AccountAuthPolicy()

        // 扩展点：依赖 account 的模块（拓扑序更晚）在各自 bootstrap 里往这里登记，
        // 读取发生在请求期，所以晚登记没有关系。account 自己不认识任何扩展。
        val extensions = port.AccountExtensions()
        ctx.bind(port.AccountExtensions::class, extensions)

        val requiredActionsLogic = RequiredActionsLogic(accountLogic, authPolicy, extensions)
        ctx.bind(RequiredActionsLogic::class, requiredActionsLogic)
        val loginDeviceLogic = AccountLoginDeviceLogic(
            log = loggerFactory.get("logic.account-login-device"),
            db = db,
        )
        ctx.bind(AccountLoginDeviceLogic::class, loginDeviceLogic)
        // 活跃会话台账：登录锚点 + 访问 IP 变化追加 + 按 ssn 精确注销。归属地反查复用 infra 的
        // IpRegionResolver（未装配则 region 留空）；吊销复用 system 的 SessionRevocation。
        val accessSessionLogic = AccountAccessSessionLogic(
            log = loggerFactory.get("logic.account-access-session"),
            db = db,
            revocation = ctx.get(security.SessionRevocation::class),
            ipRegions = ctx.getOrNull(contract.core.IpRegionResolver::class),
        )
        ctx.bind(AccountAccessSessionLogic::class, accessSessionLogic)
        // 游客开通：依赖 identityAdapter，所以不能用 @Logic（KSP 顺序是 logics 早于 bootstrap）
        // 把本模块的配置定义登记进注册表。各模块各自登记，装配层不必知道谁有哪些配置。
        ctx.getOrNull(setting.SettingDefinitionRegistry::class)?.register(setting.AccountSettingKeys.definitions)

        ctx.bind(AccountGuestLogic::class, AccountGuestLogic(
            log = loggerFactory.get("logic.account.guest"),
            db = ctx.get(neton.database.api.DbContext::class),
            identityAdapter = identityAdapter,
        ))
        // 账号偏好：限额可由产品装配层先绑定 AccountPreferenceLogic.Limits 覆盖。
        val preferenceLogic = AccountPreferenceLogic(
            log = loggerFactory.get("logic.account-preference"),
            db = db,
            limits = ctx.getOrNull(AccountPreferenceLogic.Limits::class) ?: AccountPreferenceLogic.Limits(),
        )
        ctx.bind(AccountPreferenceLogic::class, preferenceLogic)
        // Realm-scoped language resolution: register the account subject's reader into the shared
        // contract registry so a request resolves the reported language through the reader selected by
        // the authenticated realm, instead of a single global reader that two realms would fight over.
        // The site default is the product assembly's policy (spec 3.3), never a module's: account only
        // contributes its realm reader. Reuse the assembly's registry when it already bound one; if this
        // module composes first, create the container without a default so no language is invented here.
        val languageReaders = ctx.getOrNull(contract.core.LanguageReaderRegistry::class)
            ?: contract.core.LanguageReaderRegistry().also {
                ctx.bind(contract.core.LanguageReaderRegistry::class, it)
            }
        languageReaders.register(impl.BuiltinAccountIdentityAdapter.REALM, logic.userLanguageReaderFromPreferences(preferenceLogic))
        ctx.bind(AccountAuthLogic::class, AccountAuthLogic(
            log = loggerFactory.get("logic.account-auth"),
            db = ctx.get(neton.database.api.DbContext::class),
            identityAdapter = identityAdapter,
            requiredActionsLogic = requiredActionsLogic,
            verificationCodes = ctx.getOrNull(logic.VerificationCodeService::class),
            throttle = security.LoginThrottle(redis, init.loginThrottleKey(ctx)),
            socialUserLogic = socialUserLogic,
            authPolicy = authPolicy,
            extensions = extensions,
            loginDeviceLogic = loginDeviceLogic,
            preferences = preferenceLogic,
            accessSessions = accessSessionLogic,
        ))
        ctx.bind(AccountProfileLogic::class, AccountProfileLogic(
            log = loggerFactory.get("logic.account-profile"),
            accountLogic = accountLogic,
            appFileLogic = appFileLogic,
            identityAdapter = identityAdapter,
        ))
        // 访问 IP 记录器：around 拦截 app 组（在安全之后运行，能拿到 account 身份 + 可信 clientAddress
        // + UA）。请求路径只入队不阻塞，单 worker 异步落库；登录锚点行由 AccountAuthLogic 同步写。
        val accessRecorder = AccessSessionRecorder(loggerFactory.get("account.access-session"), accessSessionLogic)
        ctx.routeLifecycle().intercept("account.access-session", accessRecorder, RouteSelector(group = "app"))
        ctx.lifecycle.register("account-access-session", accessRecorder)
    }
}
