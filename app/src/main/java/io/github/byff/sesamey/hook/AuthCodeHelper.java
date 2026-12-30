package io.github.byff.sesamey.hook;

import io.github.byff.sesamey.util.XHelpers;
import io.github.byff.sesamey.util.Log;
import java.util.HashMap;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * OAuth2 授权码服务助手类
 * 用于调用目标应用的 OpenAuthExtension.getAuthCode 方法
 */
public class AuthCodeHelper {
    private static final String TAG = "Oauth2AuthCodeHelper";
    private static ClassLoader classLoader;

    /**
     * 上一次失败的完整描述。宿主侧取授权码失败往往是**确定性**的（例如 facade 为 null），
     * 每次请求都打完整堆栈会把运行日志淹没；只在失败描述变化时打堆栈，其余只记一行。
     */
    private static volatile String lastFailDesc;

    /** 同一 appId 取码请求最小间隔：失败或缓存缺失时避免高频重复登记 */
    private static final long REQUEST_COOLDOWN_MS = 2000L;
    private static final Map<String, Long> LAST_REQUEST = new ConcurrentHashMap<>();
    /** 厂商登录授权码通常一次性消费：等待容器进程回写新码的最长时间 */
    private static final long FRESH_CODE_WAIT_MS = 4500L;
    private static final Map<String, Object> FRESH_LOCKS = new ConcurrentHashMap<>();

    /**
     * 初始化 Oauth2AuthCodeHelper
     * @param loader 应用类加载器
     */
    public static void init(ClassLoader loader) {
        classLoader = loader;
        Log.record("Oauth2AuthCodeHelper 初始化完成");
    }

    /**
     * 获取授权码：优先读容器进程已取到的结果；本进程能直接取则取并共享；
     * 都取不到则按 appId 限频登记请求，交给 :lite* 容器进程代取（主进程直取为 null，返回 null 时待下轮命中）。
     */
    public static String getAuthCode(String appId) {
        if (appId == null || appId.isEmpty()) {
            return null;
        }
        String cached = AuthCodeBridge.get(appId);
        if (cached != null) {
            return cached;
        }
        // 容器进程用旧反射直取；主进程优先用 RVProxy(Oauth2AuthCodeService) 直取，
        // 这样即使没有存活的 :lite* 容器进程也能拿到全新授权码（否则厂商游戏任务全部"等待授权码"）
        String direct = isContainerProcess() ? fetchDirect(appId) : fetchViaRVProxy(appId);
        if (direct != null && !direct.isEmpty()) {
            if (isContainerProcess()) {
                AuthCodeBridge.put(appId, direct);
            }
            return direct;
        }
        long now = System.currentTimeMillis();
        Long last = LAST_REQUEST.get(appId);
        if (last == null || now - last > REQUEST_COOLDOWN_MS) {
            LAST_REQUEST.put(appId, now);
            AuthCodeBridge.request(appId);
        }
        return null;
    }

    /**
     * 获取一个**全新的**授权码并等待容器进程回写（一次性消费，读到即作废）。
     * <p>厂商登录会消耗 authCode，复用旧码会被厂商判为登录失败；因此厂商上报路径必须用本方法，
     * 失败后再次调用会重新向 :lite* 容器进程申请新码。
     *
     * @param appId     应用ID
     * @param timeoutMs 最长等待时间（毫秒）
     * @return 可用授权码，超时返回 null
     */
    public static String getFreshAuthCode(String appId, long timeoutMs) {
        if (appId == null || appId.isEmpty()) {
            return null;
        }
        if (isContainerProcess()) {
            String direct = fetchDirect(appId);
            if (direct != null && !direct.isEmpty()) {
                LAST_REQUEST.put(appId, System.currentTimeMillis());
                return direct;
            }
        } else {
            // 主进程直接走 RVProxy 取全新授权码（一次性，无需经过容器进程桥）
            String direct = fetchViaRVProxy(appId);
            if (direct != null && !direct.isEmpty()) {
                LAST_REQUEST.put(appId, System.currentTimeMillis());
                return direct;
            }
        }
        Object lock = FRESH_LOCKS.computeIfAbsent(appId, k -> new Object());
        synchronized (lock) {
            // 先作废旧码并登记新请求；AuthCodeBridge.request 允许刷新超时未消费的待取请求
            AuthCodeBridge.invalidate(appId);
            LAST_REQUEST.put(appId, System.currentTimeMillis());
            AuthCodeBridge.request(appId);
            long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
            while (true) {
                String code = AuthCodeBridge.take(appId);
                if (code != null && !code.isEmpty()) {
                    return code;
                }
                if (System.currentTimeMillis() >= deadline) {
                    return null;
                }
                try {
                    Thread.sleep(120L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
    }

    /** 作废已缓存/已消费的授权码：厂商登录结束（无论成败）都丢弃，避免下次复用旧码 */
    public static void invalidateAuthCode(String appId) {
        if (appId == null || appId.isEmpty()) {
            return;
        }
        AuthCodeBridge.invalidate(appId);
    }

    private static boolean isContainerProcess() {
        String processName = ApplicationHook.processName;
        return processName != null && processName.contains(":lite");
    }

    private static volatile String lastRvProxyFail;
    private static final java.util.List<String> RV_PROXY_SCOPES =
            java.util.Collections.singletonList("auth_base");
    private static final String RV_PROXY_STATE =
            "QnJpbmcgc21hbGwgYW5kIGJlYXV0aWZ1bCBjaGFuZ2VzIHRvIHRoZSB3b3JsZA==";

    /**
     * 主进程直接申请授权码（不依赖 :lite* 容器进程存活）。
     * <p>先走宿主 RVProxy 的 Oauth2AuthCodeService.executeAuth；失败再用 NEW 实例调用
     * Oauth2AuthCodeServiceImpl.getAuthSkipResult（与三小时公益已用路径一致）。
     * 两路都用 appId 对应的当前页 URL、auth_base 权限与标准 state，失败日志带厂商错误码便于定位。
     */
    public static String fetchViaRVProxy(String appId) {
        if (appId == null || appId.isEmpty()) {
            return null;
        }
        ClassLoader cl = ApplicationHook.getClassLoader();
        if (cl == null) {
            cl = classLoader;
        }
        if (cl == null) {
            return null;
        }
        String pageUrl = "https://" + appId + ".hybrid.alipay-eco.com/index.html";
        // 路径1：RVProxy.get(Oauth2AuthCodeService).executeAuth
        try {
            Class<?> proxy = cl.loadClass("com.alibaba.ariver.kernel.common.RVProxy");
            Class<?> serviceCls = cl.loadClass(
                    "com.alibaba.ariver.permission.api.proxy.Oauth2AuthCodeService");
            Object service = proxy.getMethod("get", Class.class).invoke(null, serviceCls);
            if (service != null) {
                Class<?> reqCls = cl.loadClass(
                        "com.alibaba.ariver.permission.openauth.model.request.AuthExecuteRequestModel");
                Object req = reqCls.newInstance();
                fillAuthRequest(req, appId, pageUrl);
                Object result = service.getClass().getMethod("executeAuth", reqCls).invoke(service, req);
                String code = extractAuthCode(result, false);
                if (code != null) {
                    return code;
                }
                noteRvProxyFail("executeAuth无效 " + describeAuthResult(result) + " appId=" + appId);
            } else {
                noteRvProxyFail("service未就绪 appId=" + appId);
            }
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            noteRvProxyFail("executeAuth异常 " + cause.getClass().getSimpleName()
                    + ":" + cause.getMessage() + " appId=" + appId);
        }
        // 路径2：自建 Oauth2AuthCodeServiceImpl 实例调 getAuthSkipResult(appId, null, req)
        try {
            Class<?> implCls = cl.loadClass("com.alibaba.ariver.rpc.biz.proxy.Oauth2AuthCodeServiceImpl");
            Object impl = implCls.newInstance();
            Class<?> reqCls = cl.loadClass(
                    "com.alibaba.ariver.permission.openauth.model.request.AuthSkipRequestModel");
            Object req = reqCls.newInstance();
            fillAuthRequest(req, appId, pageUrl);
            Object result = null;
            for (java.lang.reflect.Method m : implCls.getMethods()) {
                if ("getAuthSkipResult".equals(m.getName()) && m.getParameterTypes().length == 3) {
                    result = m.invoke(impl, appId, null, req);
                    break;
                }
            }
            String code = extractAuthCode(result, true);
            if (code != null) {
                return code;
            }
            noteRvProxyFail("getAuthSkipResult无效 " + describeAuthResult(result) + " appId=" + appId);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            noteRvProxyFail("跳过直取异常 " + cause.getClass().getSimpleName()
                    + ":" + cause.getMessage() + " appId=" + appId);
        }
        return null;
    }

    /** 填充 AuthExecuteRequestModel / AuthSkipRequestModel 共有的取码字段 */
    private static void fillAuthRequest(Object req, String appId, String pageUrl) throws Exception {
        Class<?> reqCls = req.getClass();
        reqCls.getMethod("setAppId", String.class).invoke(req, appId);
        reqCls.getMethod("setCurrentPageUrl", String.class).invoke(req, pageUrl);
        reqCls.getMethod("setFromSystem", String.class).invoke(req, "mobilegw_android");
        reqCls.getMethod("setScopeNicks", java.util.List.class).invoke(req, RV_PROXY_SCOPES);
        reqCls.getMethod("setState", String.class).invoke(req, RV_PROXY_STATE);
        invokeSetter(req, "setIsvAppId", "");
        HashMap<String, String> appExt = new HashMap<>();
        appExt.put("channel", "tinyapp");
        appExt.put("clientAppId", appId);
        invokeSetter(req, "setAppExtInfo", appExt);
        HashMap<String, String> ext = new HashMap<>();
        ext.put("tinyAppChannel", "1002");
        ext.put("quickOauthLbsAuthStatus", "-1");
        invokeSetter(req, "setExtInfo", ext);
    }

    private static void invokeSetter(Object target, String name, Object value) {
        try {
            for (java.lang.reflect.Method m : target.getClass().getMethods()) {
                if (name.equals(m.getName()) && m.getParameterTypes().length == 1
                        && (value == null || m.getParameterTypes()[0].isInstance(value))) {
                    m.invoke(target, value);
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object invokeGetter(Object target, String name) {
        if (target == null) {
            return null;
        }
        try {
            return target.getClass().getMethod(name).invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String extractAuthCode(Object result, boolean unwrap) {
        if (result == null) {
            return null;
        }
        Object obj = result;
        if (unwrap) {
            obj = invokeGetter(result, "getAuthExecuteResult");
            if (obj == null) {
                return null;
            }
        }
        Object code = invokeGetter(obj, "getAuthCode");
        if (code instanceof String && !((String) code).isEmpty()) {
            return (String) code;
        }
        return null;
    }

    private static String describeAuthResult(Object result) {
        if (result == null) {
            return "result=null";
        }
        StringBuilder sb = new StringBuilder();
        Object ok = invokeGetter(result, "getSuccess");
        Object code = invokeGetter(result, "getErrorCode");
        Object msg = invokeGetter(result, "getErrorMsg");
        sb.append("success=").append(ok);
        if (code != null) {
            sb.append(" errorCode=").append(code);
        }
        if (msg != null) {
            sb.append(" errorMsg=").append(msg);
        }
        return sb.toString();
    }

    /** 主进程直取失败只记一次同类原因，避免每个游戏都刷一条日志 */
    private static void noteRvProxyFail(String desc) {
        if (!desc.equals(lastRvProxyFail)) {
            lastRvProxyFail = desc;
            Log.i(TAG, "RVProxy取码失败: " + desc);
        }
    }

    /**
     * 本进程直接反射取码：仅 ariver 容器进程环境（:lite*）可成功，主进程返回 null。
     *
     * @param appId 应用ID
     * @return code，失败返回null
     */
    public static String fetchDirect(String appId) {
        try {
            if (classLoader == null) {
                Log.error("Oauth2AuthCodeHelper 未初始化，请先调用 init 方法");
                return null;
            }
            // 1. 获取并实例化 Oauth2AuthCodeServiceImpl 类
            Class<?> oauth2AuthCodeServiceImplClass = XHelpers.findClass(
                    "com.alibaba.ariver.rpc.biz.proxy.Oauth2AuthCodeServiceImpl",
                    classLoader
            );
            Object oauth2AuthCodeServiceImpl = XHelpers.newInstance(oauth2AuthCodeServiceImplClass);

            // 2. 获取并实例化 AuthSkipRequestModel 类
            Class<?> authSkipRequestModelClass = XHelpers.findClass(
                    "com.alibaba.ariver.permission.openauth.model.request.AuthSkipRequestModel",
                    classLoader
            );
            Object authSkipRequestModel = XHelpers.newInstance(authSkipRequestModelClass);

            // 3. 设置 AuthSkipRequestModel 的参数
            XHelpers.callMethod(authSkipRequestModel, "setAppId", appId);
            XHelpers.callMethod(
                    authSkipRequestModel,
                    "setCurrentPageUrl",
                    "https://" + appId + ".hybrid.alipay-eco.com/index.html"
            );
            XHelpers.callMethod(authSkipRequestModel, "setFromSystem", "mobilegw_android");
            // Java 中 List.of 是不可变列表，对应 Kotlin 的 listOf
            XHelpers.callMethod(authSkipRequestModel, "setScopeNicks", Collections.singletonList("auth_base"));
            XHelpers.callMethod(
                    authSkipRequestModel,
                    "setState",
                    "QnJpbmcgc21hbGwgYW5kIGJlYXV0aWZ1bCBjaGFuZ2VzIHRvIHRoZSB3b3JsZA=="
            );
            XHelpers.callMethod(authSkipRequestModel, "setIsvAppId", "");
            XHelpers.callMethod(authSkipRequestModel, "setExtInfo", new HashMap<String, String>());

            // 构建并设置 appExtInfo 参数
            HashMap<String, String> appExtInfo = new HashMap<>();
            appExtInfo.put("channel", "tinyapp");
            appExtInfo.put("clientAppId", appId);
            XHelpers.callMethod(authSkipRequestModel, "setAppExtInfo", appExtInfo);
            // 4. 调用 getAuthSkipResult 方法获取授权结果
            Object authSkipResult = XHelpers.callMethod(
                    oauth2AuthCodeServiceImpl,
                    "getAuthSkipResult",
                    "AP",
                    null,
                    authSkipRequestModel
            );

            // 5. 解析返回结果中的授权码
            if (authSkipResult != null) {
                Object authExecuteResult = XHelpers.callMethod(authSkipResult, "getAuthExecuteResult");
                if (authExecuteResult != null) {
                    Object authCodeObj = XHelpers.callMethod(authExecuteResult, "getAuthCode");
                    return authCodeObj instanceof String ? (String) authCodeObj : null;
                }
            }

            return null;
        } catch (Throwable e) {
            // 返回 null 与「确实没有授权码」无法区分，必须留痕；
            // 但同一失败会随每次请求重复出现，故只在失败描述变化时打完整堆栈
            String failDesc = String.valueOf(e);
            if (!failDesc.equals(lastFailDesc)) {
                lastFailDesc = failDesc;
                Log.printStackTrace(TAG + " 主动调用获取授权码失败", e);
            } else {
                Log.error(TAG + " 主动调用获取授权码失败: " + failDesc);
            }
            return null;
        }
    }

    /**
     * 私有化构造方法，避免类被实例化（对应 Kotlin 的 object 单例）
     */
    private AuthCodeHelper() {
        throw new UnsupportedOperationException("Utility class cannot be instantiated");
    }
}
