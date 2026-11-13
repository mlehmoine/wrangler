package dev.fart.setup

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.jetbrains.jsonSchema.extension.JsonSchemaFileProvider
import com.jetbrains.jsonSchema.extension.JsonSchemaProviderFactory
import com.jetbrains.jsonSchema.extension.SchemaType

/** Completion and validation for `.fart.json` (DESIGN §3.7). */
class FartJsonSchemaProviderFactory : JsonSchemaProviderFactory {
    override fun getProviders(project: Project): List<JsonSchemaFileProvider> = listOf(Provider)

    private object Provider : JsonSchemaFileProvider {
        override fun isAvailable(file: VirtualFile) = file.name == FartConfig.FILE_NAME
        override fun getName() = "Fart"
        override fun getSchemaFile(): VirtualFile? =
            JsonSchemaProviderFactory.getResourceFile(FartJsonSchemaProviderFactory::class.java, "/schemas/fart.schema.json")
        override fun getSchemaType() = SchemaType.embeddedSchema
    }
}
