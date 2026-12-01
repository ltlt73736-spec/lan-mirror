# 本项目没有第三方依赖、没有反射、没有 JNI，R8 的默认规则已经够用。
# 这里只补两条，都是为了让线上问题可诊断、且不被将来的改动误伤。

# 1) 保留类名/方法名。
#    App.kt、MirrorService.kt、RawVideoServer.kt 多处用 `e.javaClass.simpleName`
#    拼错误信息写进 EventLog（手机首页能看到的那些红字）。混淆后这些会变成
#    `a.b.c`，等于把唯一的现场线索抹掉了。
#    只保留名字，不阻止 R8 删除未使用代码或内联。
-keepnames class com.sleepeveryday.lanmirror.** { *; }

# 2) 两个系统组件显式保留。
#    Manifest 里声明的组件 R8 本来就会 keep，写在这里是防止将来有人
#    为了「瘦身」加了 -keep 的通配排除、或把 manifest 改成动态注册。
-keep class com.sleepeveryday.lanmirror.MirrorService { *; }
-keep class com.sleepeveryday.lanmirror.input.RemoteInputService { *; }
# 无障碍服务的配置 XML 通过 meta-data 引用，类被删了系统就找不到服务
-keep class * extends android.accessibilityservice.AccessibilityService { *; }
