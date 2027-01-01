import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies

class AndroidLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("com.android.library")
        pluginManager.apply("org.jetbrains.kotlin.android")
        extensions.configure<LibraryExtension> {
            configureKotlinAndroid(this)
            // 命名空间按模块路径生成：:core:network → com.hearth.core.network
            namespace = "com.hearth" + path.replace(':', '.')
            // 各库模块不需要单独的混淆规则：kotlinx.serialization、Retrofit 等已随库发布官方规则，
            // 应用级补充规则集中在 app/proguard-rules.pro
        }
        dependencies {
            add("testImplementation", libs.findLibrary("junit").get())
            add("testImplementation", libs.findLibrary("kotlinx-coroutines-test").get())
        }
    }
}
