package com.freeapi.proxy.ui

/**
 * 设置页宿主接口：提供子页面导航能力。
 *
 * 设置页现在是底部 Tab 之一，但其内部包含多个功能入口（日志、充电线等）。
 * 点击入口后，设置页容器内切换到对应的子 Fragment，顶部有返回按钮。
 */
interface SettingsHost {
    /** 打开日志子页面 */
    fun openLogPage()

    /** 打开充电线子页面 */
    fun openCablePage()

    /** 从子页面返回到设置主页面，返回是否真的返回了（即之前是否在子页面） */
    fun popSettingsSubPage(): Boolean

    /** 当前是否在设置的子页面（用于返回键拦截） */
    fun isInSettingsSubPage(): Boolean
}
