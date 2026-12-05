package io.github.mlehmoine.wrangler.setup

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.jetbrains.jsonSchema.extension.JsonSchemaFileProvider
import com.jetbrains.jsonSchema.extension.JsonSchemaProviderFactory
import com.jetbrains.jsonSchema.extension.SchemaType

/** Completion and validation for `.wrangler.json` (DESIGN §3.7). */
class WranglerJsonSchemaProviderFactory : JsonSchemaProviderFactory {
    override fun getProviders(project: Project): List<JsonSchemaFileProvider> = listOf(Provider)

    private object Provider : JsonSchemaFileProvider {
        override fun isAvailable(file: VirtualFile) = file.name == WranglerConfig.FILE_NAME || file.name == WranglerConfig.LEGACY_FILE_NAME
        override fun getName() = "Wrangler"
        override fun getSchemaFile(): VirtualFile? =
            JsonSchemaProviderFactory.getResourceFile(WranglerJsonSchemaProviderFactory::class.java, "/schemas/wrangler.schema.json")
        override fun getSchemaType() = SchemaType.embeddedSchema
    }
}
