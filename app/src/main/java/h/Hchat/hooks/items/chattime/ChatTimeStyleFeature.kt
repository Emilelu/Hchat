package h.Hchat.hooks.items.chattime

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.event.Events
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.items.editmsg.MessageTimeEditor
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.ClassMatcher
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class ChatTimeStyleFeature : BaseFeature() {
    private var runtime: ChatTimeStyleRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "会话时间样式"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(ChatTimeStyleSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        runtime = ChatTimeStyleRuntime(context)
        trackSubscription(WeChatApis.lifecycle()?.subscribe { event ->
            if (event.isDestroy) runtime?.editor?.closeDialogFor(event.activity)
        })
        scheduleInstall()
        subscribe(Events.DexReady::class.java) { scheduleInstall() }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        runtime?.destroy()
        runtime = null
    }

    private fun scheduleInstall() {
        DexInstallScheduler.schedule(ID, name()) {
            runtime?.install() == true
        }
    }

    companion object {
        const val ID = "chat_time_style"
    }
}

private class ChatTimeStyleRuntime(
    private val context: FeatureContext
) {
    private data class BoundTime(
        val msgId: Long,
        val msgSvrId: Long,
        val createTime: Long,
        val position: Int,
        val nativeText: CharSequence,
        val nativeVisibility: Int,
        val holder: WeakReference<Any>,
        val root: WeakReference<View>,
        val talker: String,
        var edit: MessageTimeEditor.Binding? = null
    )

    private val prefs = HchatStorage.preferences(context.hostContext(), ChatTimeStyleSettings.PREFS_NAME)
    private val methodPrefs = DexMethodCache.prefs(context.hostContext(), "Hchat_chat_time_style_method_cache")
    private val rootFieldCache = ConcurrentHashMap<Class<*>, Field>()
    private val timeFieldCache = ConcurrentHashMap<Class<*>, Field>()
    private val unsupportedTimeHolders = ConcurrentHashMap.newKeySet<Class<*>>()
    private val bindings = Collections.synchronizedMap(WeakHashMap<TextView, BoundTime>())
    private val mainHandler = Handler(Looper.getMainLooper())
    val editor = MessageTimeEditor(context, ::refreshAttachedTimes)
    @Volatile private var destroyed = false
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == ChatTimeStyleSettings.KEY_ENABLE ||
            key == ChatTimeStyleSettings.KEY_MODE ||
            key == ChatTimeStyleSettings.KEY_TIME_FORMAT
        ) {
            refreshAttachedTimes()
        }
    }

    private val legacyDebug = AtomicInteger(0)
    @Volatile private var installed = false

    init {
        prefs.registerOnSharedPreferenceChangeListener(preferenceListener)
        editor.start()
    }

    fun destroy() {
        destroyed = true
        prefs.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        editor.destroy()
        refreshAttachedTimes()
    }

    @Synchronized
    fun install(): Boolean {
        if (installed) return true
        // 8.0.4x 没有 MvvmChattingItem，旧缓存可能是脏的，直接走适配器分支。
        if (WeChatApis.version()?.versionName()?.startsWith("8.0.4") == true) {
            if (installLegacyItemTimeHook()) return true
            if (installLegacyAdapterHook()) return true
        }
        val method = locateBindMethod() ?: run {
            HLog.e("$TAG 定位聊天时间绑定方法失败")
            if (installLegacyAdapterHook()) return true
            return false
        }
        return runCatching {
            HookRegistry.get().intercept(method, "${ChatTimeStyleFeature.ID}.bind_time") { chain ->
                val active = needsBinding()
                val args = if (active || bindings.isNotEmpty()) chain.args.toTypedArray() else null
                val timeHolder = if (args != null) {
                    captureTimeHolder(args).also { restoreBoundTime(args, it) }
                } else null
                val result = chain.proceed()
                if (active && args != null && needsBinding()) {
                    bindTime(chain.thisObject, args, timeHolder)
                }
                result
            }
            installed = true
            true
        }.getOrElse {
            HLog.e("$TAG 安装聊天时间样式 Hook 失败: ${it.message}", it)
            false
        }
    }

    private fun bindTime(owner: Any?, args: Array<Any?>?, capturedTimeHolder: Any?) {
        val mode = currentMode()
        val holder = messageHolder(args) ?: return
        val root = findRootView(holder) ?: return
        val timeView = findBoundTimeView(holder, root, capturedTimeHolder) ?: return
        val message = resolveCurrentMessage(owner, args)
        val createTime = message?.let(::messageCreateTime) ?: 0L
        if (message == null || createTime <= 0L) {
            synchronized(bindings) { bindings.remove(timeView) }
            return
        }
        val bound = BoundTime(
            msgId = messageId(message),
            msgSvrId = messageServerId(message),
            createTime = createTime,
            position = messagePosition(args),
            nativeText = timeView.text ?: "",
            nativeVisibility = timeView.visibility,
            holder = WeakReference(holder),
            root = WeakReference(root),
            talker = KavaReflector.readField(message, "field_talker") as? String ?: ""
        )
        bindings[timeView] = bound
        applyStyle(timeView, bound, mode)
    }

    private fun restoreBoundTime(args: Array<Any?>?, capturedTimeHolder: Any?) {
        val holder = messageHolder(args) ?: return
        val root = findRootView(holder) ?: return
        val timeView = findBoundTimeView(holder, root, capturedTimeHolder) ?: return
        val bound = synchronized(bindings) { bindings.remove(timeView) } ?: return
        restore(timeView, bound)
    }

    private fun captureTimeHolder(args: Array<Any?>?): Any? {
        val holder = messageHolder(args) ?: return null
        val root = findRootView(holder) ?: return null
        return root.tag?.takeIf { taggedHolder ->
            findTimeView(taggedHolder)?.let { isViewWithinRoot(it, root) } == true
        }
    }

    private fun findBoundTimeView(holder: Any, root: View, capturedTimeHolder: Any?): TextView? {
        if (capturedTimeHolder != null) {
            findTimeView(capturedTimeHolder)
                ?.takeIf { isViewWithinRoot(it, root) }
                ?.let { return it }
        }

        findTimeView(holder)
            ?.takeIf { isViewWithinRoot(it, root) }
            ?.let { return it }

        // 微信把真正的聊天 BaseViewHolder 放在 itemView.tag 中；它本身通常
        // 没有 itemView 字段，不能再通过 findRootView(tag) 反查根 View。
        val taggedHolder = root.tag
        if (taggedHolder != null && taggedHolder !== holder) {
            findTimeView(taggedHolder)
                ?.takeIf { isViewWithinRoot(it, root) }
                ?.let { return it }
        }
        return null
    }

    private fun isViewWithinRoot(view: View, root: View): Boolean {
        var current: View? = view
        var depth = 0
        while (current != null && depth++ < 32) {
            if (current === root) return true
            current = current.parent as? View
        }
        return false
    }

    private fun needsBinding(): Boolean = !destroyed &&
        (editor.enabled || currentMode() != ChatTimeStyleSettings.MODE_ORIGINAL)

    private fun restore(view: TextView, bound: BoundTime) {
        bound.edit?.detach(view)
        bound.edit = null
        view.text = bound.nativeText
        view.visibility = bound.nativeVisibility
    }

    private fun applyStyle(view: TextView, bound: BoundTime, mode: String) {
        val visibility = when (mode) {
            ChatTimeStyleSettings.MODE_HIDDEN -> View.GONE
            ChatTimeStyleSettings.MODE_EVERY -> View.VISIBLE
            else -> bound.nativeVisibility
        }
        if (visibility == View.VISIBLE && editor.enabled) {
            if (bound.edit == null) bound.edit = editor.bind(bound.talker, bound.msgId, bound.createTime)
            bound.edit?.attach(view)
        } else {
            bound.edit?.detach(view)
            bound.edit = null
        }
        val edited = bound.edit?.editedTime()
        val text = when {
            visibility != View.VISIBLE -> bound.nativeText
            mode == ChatTimeStyleSettings.MODE_CUSTOM || mode == ChatTimeStyleSettings.MODE_EVERY ->
                formatTime(edited ?: bound.createTime)
            edited != null -> editor.nativeText(view.context, edited)
            else -> bound.nativeText
        }
        if (view.text != text) view.text = text
        if (view.visibility != visibility) view.visibility = visibility
    }

    private fun refreshAttachedTimes() {
        // 编辑保存、样式变化和卸载共用同一次绑定校验，刷新前重新读取最新开关。
        val attached = synchronized(bindings) { bindings.entries.map { it.key to it.value } }
        if (attached.isEmpty()) return
        mainHandler.post {
            val active = needsBinding()
            val mode = currentMode()
            for ((view, bound) in attached) {
                if (!isCurrentBinding(view, bound)) continue
                val root = bound.root.get()
                if (active && root != null && isViewWithinRoot(view, root)) {
                    applyStyle(view, bound, mode)
                } else {
                    bindings.remove(view)
                    restore(view, bound)
                }
            }
        }
    }

    private fun isCurrentBinding(view: TextView, bound: BoundTime): Boolean =
        synchronized(bindings) { bindings[view] === bound }

    private fun isEnabled(): Boolean = prefs.getBoolean(
        ChatTimeStyleSettings.KEY_ENABLE,
        ChatTimeStyleSettings.DEFAULT_ENABLE
    )

    private fun currentMode(): String {
        if (!isEnabled()) return ChatTimeStyleSettings.MODE_ORIGINAL
        return ChatTimeStyleSettings.normalizeMode(
            prefs.getString(ChatTimeStyleSettings.KEY_MODE, ChatTimeStyleSettings.DEFAULT_MODE)
        )
    }

    private fun formatTime(timestamp: Long): String {
        val pattern = prefs.getString(
            ChatTimeStyleSettings.KEY_TIME_FORMAT,
            ChatTimeStyleSettings.DEFAULT_TIME_FORMAT
        ).orEmpty().ifBlank { ChatTimeStyleSettings.DEFAULT_TIME_FORMAT }
        return runCatching {
            SimpleDateFormat(pattern, Locale.getDefault()).format(Date(timestamp))
        }.getOrElse {
            SimpleDateFormat(ChatTimeStyleSettings.DEFAULT_TIME_FORMAT, Locale.getDefault())
                .format(Date(timestamp))
        }
    }

    /**
     * 8.0.42 兼容：聊天条目是 RecyclerView（h24.b extends a94.m），
     * 绑定入口是 Z4 -> D5(holder, position, payloads)。
     * 这里按适配器日志标签定位类，挂 D5，再从 holder.itemView 找到时间 TextView 改写。
     */
    /**
     * 8.0.42 真正的聊天时间标签入口：
     * com.tencent.mm.ui.chatting.viewitems.i#h(i$c holder, q24.b presenter, f4 msg, String)
     * 内部会调用 i#g0 设置 holder.userTV 的文本，这里直接在条目上按设置改写。
     */
    private fun installLegacyItemTimeHook(): Boolean {
        val loader = context.hostClassLoader()
        val methods = runCatching {
            context.dexKitBridge().findMethod(FindMethod().apply {
                matcher(MethodMatcher().apply {
                    paramTypes(
                        "com.tencent.mm.ui.chatting.viewitems.i\$c",
                        "q24.b",
                        "com.tencent.mm.storage.f4",
                        "java.lang.String"
                    )
                    returnType("void")
                })
            }).mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
                .filter { !KavaReflector.isAbstract(it) && !KavaReflector.isStatic(it) }
                .distinctBy { it.declaringClass.name + "#" + it.name }
        }.getOrElse { emptyList() }
        HLog.e("$TAG 8.0.42 条目时间方法候选=${methods.size}")
        if (methods.isEmpty()) return false
        val timeField = KavaReflector.findFieldRecursive(methods.first().parameterTypes[0], "userTV")
            ?: return false
        var hooked = 0
        for (method in methods) {
            val ok = runCatching {
                HookRegistry.get().intercept(method, "${ChatTimeStyleFeature.ID}.item_time.${method.declaringClass.simpleName}") { chain ->
                    val result = chain.proceed()
                    runCatching { applyItemTime(chain.args.toTypedArray(), timeField) }
                    result
                }
                true
            }.getOrElse { error ->
                HLog.e("$TAG 8.0.42 条目时间 Hook 失败 ${method.declaringClass.name}#${method.name}: ${error.message}")
                false
            }
            if (ok) hooked++
        }
        if (hooked > 0) {
            installed = true
            HLog.e("$TAG 8.0.42 聊天时间(条目) Hook 已安装 $hooked 个实现")
        }
        return hooked > 0
    }

    private fun applyItemTime(args: Array<Any?>?, timeField: Field) {
        if (!needsBinding()) return
        val holder = args?.getOrNull(0) ?: return
        val message = args.getOrNull(2) ?: return
        val timeView = KavaReflector.readField(timeField, holder) as? TextView ?: return
        val raw = runCatching {
            KavaReflector.invokeMethod(message, "getCreateTime") as? Number
        }.getOrNull()?.toLong() ?: 0L
        if (raw <= 0L) return
        // 8.0.42 的 getCreateTime 返回毫秒；老版本是秒，统一换算成毫秒。
        val millis = if (raw > 100000000000L) raw else raw * 1000L
        when (currentMode()) {
            ChatTimeStyleSettings.MODE_HIDDEN -> timeView.visibility = View.GONE
            ChatTimeStyleSettings.MODE_EVERY -> {
                timeView.visibility = View.VISIBLE
                timeView.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(millis))
            }
            ChatTimeStyleSettings.MODE_CUSTOM -> {
                timeView.visibility = View.VISIBLE
                timeView.text = formatTime(millis)
            }
            else -> Unit
        }
    }

    private fun installLegacyAdapterHook(): Boolean {
        val loader = context.hostClassLoader()
        val candidates = runCatching {
            val found = ArrayList<Class<*>>()
            for (anchor in listOf("MicroMsg.ChattingDataAdapterV2", "[onBindViewHolder] isSDCardAvailable")) {
                context.dexKitBridge().findClass(FindClass().apply {
                    matcher(ClassMatcher().apply { usingStrings(listOf(anchor)) })
                }).mapNotNullTo(found) { KavaReflector.loadClass(it.name, loader) }
            }
            found.distinct()
        }.getOrElse { emptyList() }
        HLog.e("$TAG 8.0.42 adapter 候选=${candidates.size} ${candidates.joinToString { it.name }}")
        fun isViewHolder(cls: Class<*>): Boolean {
            var current: Class<*>? = cls
            while (current != null && current != Any::class.java) {
                if (current.name.startsWith("androidx.recyclerview.widget.RecyclerView$")) return true
                current = current.superclass
            }
            return false
        }
        fun bindOf(cls: Class<*>): Method? = KavaReflector.declaredMethods(cls).firstOrNull { m ->
            m.returnType == Void.TYPE && m.parameterTypes.size == 2 &&
                isViewHolder(m.parameterTypes[0]) &&
                m.parameterTypes[1] == Integer.TYPE
        }
        val adapterClass = candidates.firstOrNull { it.name == "h24.b" && bindOf(it) != null }
            ?: candidates.firstOrNull { bindOf(it) != null } ?: return false
        val bind = bindOf(adapterClass) ?: return false
        HLog.e("$TAG 8.0.42 adapter=${adapterClass.name} bind=${bind.name}")
        val messageAt = KavaReflector.declaredMethods(adapterClass).firstOrNull { m ->
            m.parameterTypes.contentEquals(arrayOf(Integer.TYPE)) &&
                m.returnType.name.startsWith("com.tencent.mm.storage.")
        }
        return runCatching {
            HookRegistry.get().intercept(bind, "${ChatTimeStyleFeature.ID}.legacy_bind") { chain ->
                val result = chain.proceed()
                HLog.e("$TAG 8.0.42 legacy callback fired")
                runCatching { applyLegacyTime(chain.thisObject, chain.args.toTypedArray(), messageAt) }
                result
            }
            installed = true
            HLog.e("$TAG 8.0.42 聊天时间样式 Hook 已安装: ${adapterClass.name}#${bind.name}")
            true
        }.getOrElse { error ->
            HLog.e("$TAG 8.0.42 聊天时间样式 Hook 安装失败: ${error.message}", error)
            false
        }
    }

    private fun applyLegacyTime(owner: Any?, args: Array<Any?>?, messageAt: Method?) {
        if (!needsBinding()) return
        val debug = legacyDebug.getAndIncrement() < 6
        val position = (args?.getOrNull(1) as? Number)?.toInt() ?: return
        val holder = args?.getOrNull(0) ?: return
        if (debug) HLog.e("$TAG 8.0.42 legacy enter holder=${holder.javaClass.name}")
        val itemViewField = KavaReflector.findFieldRecursive(holder.javaClass, "itemView")
        if (itemViewField == null) {
            if (debug) HLog.e("$TAG 8.0.42 legacy 无 itemView 字段")
            return
        }
        val itemView = KavaReflector.readField(itemViewField, holder) as? View
        if (itemView == null) {
            if (debug) HLog.e("$TAG 8.0.42 legacy itemView 为空")
            return
        }
        val timeView = findLegacyTimeLabel(itemView)
        if (timeView == null) {
            if (debug) HLog.e("$TAG 8.0.42 legacy 未找到时间标签 children=${(itemView as? ViewGroup)?.childCount}")
            return
        }
        when (currentMode()) {
            ChatTimeStyleSettings.MODE_HIDDEN -> timeView.visibility = View.GONE
            ChatTimeStyleSettings.MODE_EVERY, ChatTimeStyleSettings.MODE_CUSTOM -> {
                val message = messageAt?.let { m ->
                    runCatching { KavaReflector.invoke(m, owner, position) }.getOrNull()
                } ?: (KavaReflector.readField(owner, "f") as? List<*>)?.getOrNull(position)
                val seconds = message?.let { m ->
                    runCatching { KavaReflector.invokeMethod(m, "getCreateTime") as? Number }
                        .getOrNull()?.toLong()
                } ?: 0L
                if (debug) {
                    HLog.e("$TAG 8.0.42 legacy pos=$position text=${timeView.text} secs=$seconds msg=${message != null}")
                }
                if (seconds > 0L) {
                    timeView.visibility = View.VISIBLE
                    timeView.text = if (currentMode() == ChatTimeStyleSettings.MODE_EVERY) {
                        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(seconds * 1000L))
                    } else {
                        formatTime(seconds * 1000L)
                    }
                }
            }
            else -> Unit
        }
    }

    private fun findLegacyTimeLabel(root: View): TextView? {
        val pattern = Regex(
            "^(\\d{1,2}:\\d{2}|昨天.*|前天.*|星期.*|\\d{1,2}月\\d{1,2}日.*|\\d{4}年.*)$"
        )
        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            if (view is TextView) {
                val text = view.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty() && pattern.matches(text)) return view
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
        return null
    }

    private fun locateBindMethod(): Method? {
        val cacheKey = methodCacheKey()
        DexMethodCache.load(methodPrefs, cacheKey, context.hostClassLoader(), CACHE_BIND_METHOD)
            ?.takeIf(::isBindCandidate)
            ?.let { return it }
        val methods = runCatching {
            context.dexKitBridge().findMethod(
                FindMethod().apply {
                    matcher(
                        MethodMatcher().apply {
                            usingStrings(listOf("MicroMsg.MvvmChattingItem", "[onBindView]"))
                        }
                    )
                }
            ).mapNotNull { data ->
                runCatching { data.getMethodInstance(context.hostClassLoader()) }.getOrNull()
            }
        }.getOrElse {
            HLog.e("$TAG 定位聊天时间绑定方法异常: ${it.message}", it)
            emptyList()
        }
        val method = methods.firstOrNull(::isBindCandidate)
        if (method != null) {
            DexMethodCache.save(methodPrefs, cacheKey, CACHE_BIND_METHOD, method)
        } else {
            DexMethodCache.clear(methodPrefs, cacheKey, CACHE_BIND_METHOD)
        }
        return method
    }

    private fun isBindCandidate(method: Method): Boolean {
        val types = method.parameterTypes
        return method.returnType == Void.TYPE &&
            types.size == 6 &&
            isLikelyViewHolderClass(types[0]) &&
            !types[1].isPrimitive &&
            types[2] == Integer.TYPE &&
            types[3] == Integer.TYPE &&
            types[4] == java.lang.Boolean.TYPE &&
            java.util.List::class.java.isAssignableFrom(types[5])
    }

    private fun isLikelyViewHolderClass(clazz: Class<*>): Boolean {
        if (findRootField(clazz) != null) return true
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            if (KavaReflector.declaredFields(current).any { View::class.java.isAssignableFrom(it.type) }) return true
            current = current.superclass
        }
        return false
    }

    private fun messageHolder(args: Array<Any?>?): Any? {
        return args?.getOrNull(0)?.takeIf { findRootView(it) != null }
    }

    private fun findRootView(holder: Any): View? {
        (KavaReflector.readField(holder, "itemView") as? View)?.let { return it }
        return KavaReflector.readField(findRootField(holder.javaClass), holder) as? View
    }

    private fun findRootField(clazz: Class<*>): Field? {
        rootFieldCache[clazz]?.let { return it }
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            val field = KavaReflector.declaredFields(current).firstOrNull {
                it.name == "itemView" || it.type == View::class.java
            }
            if (field != null) {
                rootFieldCache[clazz] = field
                return field
            }
            current = current.superclass
        }
        return null
    }

    private fun findTimeView(holder: Any): TextView? {
        timeFieldCache[holder.javaClass]?.let {
            return KavaReflector.readField(it, holder) as? TextView
        }
        if (holder.javaClass in unsupportedTimeHolders) return null
        var current: Class<*>? = holder.javaClass
        while (current != null && current != Any::class.java) {
            val field = KavaReflector.declaredFields(current).firstOrNull {
                it.name == "timeTV" && TextView::class.java.isAssignableFrom(it.type)
            }
            if (field != null) {
                timeFieldCache[holder.javaClass] = field
                return KavaReflector.readField(field, holder) as? TextView
            }
            current = current.superclass
        }
        unsupportedTimeHolders += holder.javaClass
        return null
    }

    private fun resolveCurrentMessage(owner: Any?, args: Array<Any?>?): Any? {
        // 微信原生绑定方法使用第二参数完成当前行的实际渲染。优先使用它，避免
        // RecyclerView 异步复用期间 data[position] 暂时仍指向会话内旧对象。
        resolveMessageItem(args?.getOrNull(1))?.let { return it }

        val position = messagePosition(args)
        if (owner != null && position >= 0) {
            val adapter = KavaReflector.readField(owner, "h")
            val data = adapter?.let { KavaReflector.invokeMethod(it, "getData") }
            itemAt(data, position)?.let { itemAtPosition ->
                resolveMessageItem(itemAtPosition)?.let { return it }
            }
        }
        return null
    }

    private fun resolveMessageItem(item: Any?): Any? {
        if (item == null) return null
        if (isNativeMessage(item)) return item

        val nested = KavaReflector.readField(item, "d")
        if (nested != null) {
            KavaReflector.readField(nested, "b")
                ?.takeIf(::isNativeMessage)
                ?.let { return it }
        }

        return KavaReflector.readField(item, "e")
            ?.takeIf(::isNativeMessage)
    }

    private fun itemAt(data: Any?, position: Int): Any? {
        return (data as? List<*>)?.getOrNull(position)
    }

    private fun isNativeMessage(value: Any): Boolean {
        if (!value.javaClass.name.startsWith("com.tencent.mm.storage.")) return false
        return messageCreateTime(value) > 0L && messageId(value) > 0L
    }

    private fun messageCreateTime(message: Any): Long {
        parseLong(KavaReflector.invoke(KavaReflector.findMethod(message.javaClass, "getCreateTime"), message))
            ?.let(::normalizeCreateTime)
            ?.let { if (it > 0L) return it }
        for (name in arrayOf("field_createTime", "createTime")) {
            parseLong(KavaReflector.readField(message, name))
                ?.let(::normalizeCreateTime)
                ?.let { if (it > 0L) return it }
        }
        return 0L
    }

    private fun normalizeCreateTime(value: Long): Long {
        return if (value in 1L until 10_000_000_000L) value * 1000L else value
    }

    private fun messageId(message: Any): Long {
        for (name in arrayOf("getMsgId", "getMsgID")) {
            parseLong(KavaReflector.invoke(KavaReflector.findMethod(message.javaClass, name), message))
                ?.let { if (it > 0L) return it }
        }
        for (name in arrayOf("field_msgId", "msgId", "msgID")) {
            parseLong(KavaReflector.readField(message, name))?.let { if (it > 0L) return it }
        }
        return 0L
    }

    private fun messageServerId(message: Any): Long {
        for (name in arrayOf("getMsgSvrId", "getMsgSvrID")) {
            parseLong(KavaReflector.invoke(KavaReflector.findMethod(message.javaClass, name), message))
                ?.let { if (it > 0L) return it }
        }
        for (name in arrayOf("field_msgSvrId", "msgSvrId", "msgSvrID")) {
            parseLong(KavaReflector.readField(message, name))?.let { if (it > 0L) return it }
        }
        return 0L
    }

    private fun messagePosition(args: Array<Any?>?): Int =
        parseInt(args?.getOrNull(2)) ?: -1

    private fun parseLong(value: Any?): Long? = when (value) {
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull()
        else -> null
    }

    private fun parseInt(value: Any?): Int? = when (value) {
        is Number -> value.toInt()
        is String -> value.trim().toIntOrNull()
        else -> null
    }

    private fun methodCacheKey(): String {
        return DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
            .takeIf { it.isNotBlank() }
            ?.let { "$it|$CACHE_SCHEMA" }
            .orEmpty()
    }

    private companion object {
        const val TAG = "[Hchat:ChatTimeStyle]"
        const val CACHE_SCHEMA = "chat_time_style_v2"
        const val CACHE_BIND_METHOD = "chat_time_bind"
    }
}
