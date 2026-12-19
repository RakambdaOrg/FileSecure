package fr.rakambda.filesecure.config

import tools.jackson.core.JsonParser
import tools.jackson.core.ObjectReadContext
import tools.jackson.core.TokenStreamLocation
import tools.jackson.core.io.ContentReference
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.deser.DeserializationProblemHandler
import tools.jackson.databind.exc.UnrecognizedPropertyException
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.DoubleNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.LongNode
import tools.jackson.databind.node.MissingNode
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.node.StringNode
import tools.jackson.databind.node.TreeTraversingParser
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Compose
import org.snakeyaml.engine.v2.nodes.MappingNode
import org.snakeyaml.engine.v2.nodes.Node
import org.snakeyaml.engine.v2.nodes.ScalarNode
import org.snakeyaml.engine.v2.nodes.SequenceNode
import org.snakeyaml.engine.v2.nodes.Tag
import java.io.Reader
import java.math.BigInteger
import java.util.Collections
import java.util.IdentityHashMap

/**
 * A configuration tree remembering where its nodes were read, so binding errors can tell the line of the faulty value.
 */
internal class ConfigurationTree(
	val root: JsonNode,
	private val locations: Map<JsonNode, TokenStreamLocation> = emptyMap(),
){
	fun <T> bind(mapper: ObjectMapper, node: JsonNode, type: Class<T>): T{
		val parser = LocatingParser(node)
		return mapper.readerFor(type).withHandler(UnknownPropertyLocator(parser)).readValue(parser)
	}

	private inner class LocatingParser(node: JsonNode) : TreeTraversingParser(node, ObjectReadContext.empty()){
		override fun currentTokenLocation(): TokenStreamLocation = currentNode()?.let { locations[it] } ?: TokenStreamLocation.NA

		override fun currentLocation(): TokenStreamLocation = currentTokenLocation()
	}

	/**
	 * Jackson replays unknown properties from a buffer that doesn't know where they were read, so the failure is raised from the tree's parser instead.
	 */
	private class UnknownPropertyLocator(private val parser: JsonParser) : DeserializationProblemHandler(){
		override fun handleUnknownProperty(context: DeserializationContext, p: JsonParser, deserializer: ValueDeserializer<*>?, beanOrClass: Any?, propertyName: String?): Boolean =
			throw UnrecognizedPropertyException.from(parser, beanOrClass, propertyName, deserializer?.knownPropertyNames)
	}

	companion object{
		private val INTEGER = Regex("[-+]?(0|[1-9][0-9]*)")
		private val DECIMAL = Regex("[-+]?(\\.[0-9]+|[0-9]+(\\.[0-9]*)?)([eE][-+]?[0-9]+)?")
		private val BOOLEAN = Regex("true|True|TRUE|false|False|FALSE")

		/**
		 * Reads a YAML document, resolving anchors, aliases and `<<` merge keys. Scalars are typed like Jackson's YAML parser does: only `true` and
		 * `false` are booleans, other YAML 1.1 forms (`yes`, `on`, dates, octal numbers...) stay text.
		 */
		fun readYaml(reader: Reader): ConfigurationTree{
			val settings = LoadSettings.builder().setMaxAliasesForCollections(1000).build()
			val document = Compose(settings).composeReader(reader).orElse(null) ?: return ConfigurationTree(MissingNode.getInstance())
			val converter = YamlConverter()
			return ConfigurationTree(converter.convert(document), converter.locations)
		}

		private class YamlConverter{
			val locations = IdentityHashMap<JsonNode, TokenStreamLocation>()
			private val nodes = JsonNodeFactory.instance
			private val visiting = Collections.newSetFromMap(IdentityHashMap<Node, Boolean>())

			fun convert(node: Node): JsonNode{
				if(!visiting.add(node)){
					throw InvalidConfigurationException("Recursive alias at ${position(node)}")
				}
				try{
					val result = when(node){
						is ScalarNode -> scalar(node)
						is SequenceNode -> nodes.arrayNode().addAll(node.value.map(::convert))
						is MappingNode -> mapping(node)
						else -> throw InvalidConfigurationException("Unsupported YAML node at ${position(node)}")
					}
					locations[result] = node.startMark.get().let { TokenStreamLocation(ContentReference.rawReference(true, ""), -1L, -1L, it.line + 1, it.column + 1) }
					return result
				}
				finally{
					visiting.remove(node)
				}
			}

			private fun scalar(node: ScalarNode): JsonNode{
				val value = node.value
				if(!node.isPlain){
					return StringNode(value)
				}
				return when{
					node.tag == Tag.NULL -> nodes.nullNode()
					node.tag == Tag.BOOL && BOOLEAN.matches(value) -> nodes.booleanNode(value.equals("true", ignoreCase = true))
					node.tag == Tag.INT && INTEGER.matches(value) -> value.toLongOrNull()?.let(::LongNode) ?: nodes.numberNode(BigInteger(value))
					node.tag == Tag.FLOAT && DECIMAL.matches(value) -> DoubleNode(value.toDouble())
					else -> StringNode(value)
				}
			}

			private fun mapping(node: MappingNode): ObjectNode{
				val result = nodes.objectNode()
				val merged = mutableListOf<Node>()
				for(tuple in node.value){
					val key = tuple.keyNode
					if(key is ScalarNode && key.isPlain && key.value == "<<"){
						merged += tuple.valueNode
						continue
					}
					if(key !is ScalarNode){
						throw InvalidConfigurationException("Keys must be plain values, at ${position(key)}")
					}
					if(result.has(key.value)){
						throw InvalidConfigurationException("Duplicate key '${key.value}' at ${position(key)}")
					}
					result.set(key.value, convert(tuple.valueNode))
				}
				merged.flatMap { if(it is SequenceNode) it.value else listOf(it) }.forEach { source ->
					val values = convert(source) as? ObjectNode ?: throw InvalidConfigurationException("'<<' must be given mappings, at ${position(source)}")
					values.properties().filter { !result.has(it.key) }.forEach { result.set(it.key, it.value) }
				}
				return result
			}

			private fun position(node: Node): String = node.startMark.map { "line ${it.line + 1}, column ${it.column + 1}" }.orElse("unknown position")
		}
	}
}
