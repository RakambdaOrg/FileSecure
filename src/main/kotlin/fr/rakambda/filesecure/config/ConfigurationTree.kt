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
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.Mark
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode
import org.yaml.snakeyaml.nodes.Tag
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
			val options = LoaderOptions().apply {
				maxAliasesForCollections = 1000
			}
			val document = Yaml(SafeConstructor(options)).compose(reader) ?: return ConfigurationTree(MissingNode.getInstance())
			val converter = YamlConverter()
			return ConfigurationTree(converter.convert(document), converter.locations)
		}

		private class YamlConverter{
			val locations = IdentityHashMap<JsonNode, TokenStreamLocation>()
			private val nodes = JsonNodeFactory.instance
			private val visiting = Collections.newSetFromMap(IdentityHashMap<Node, Boolean>())

			fun convert(node: Node): JsonNode{
				if(!visiting.add(node)){
					throw InvalidConfigurationException("Recursive alias at ${position(node.startMark)}")
				}
				try{
					val result = when(node){
						is ScalarNode -> scalar(node)
						is SequenceNode -> nodes.arrayNode().addAll(node.value.map(::convert))
						is MappingNode -> mapping(node)
						else -> throw InvalidConfigurationException("Unsupported YAML node at ${position(node.startMark)}")
					}
					locations[result] = node.startMark.let { TokenStreamLocation(ContentReference.rawReference(true, ""), -1L, -1L, it.line + 1, it.column + 1) }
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
					if(key.tag == Tag.MERGE){
						merged += tuple.valueNode
						continue
					}
					if(key !is ScalarNode){
						throw InvalidConfigurationException("Keys must be plain values, at ${position(key.startMark)}")
					}
					if(result.has(key.value)){
						throw InvalidConfigurationException("Duplicate key '${key.value}' at ${position(key.startMark)}")
					}
					result.set(key.value, convert(tuple.valueNode))
				}
				merged.flatMap { if(it is SequenceNode) it.value else listOf(it) }.forEach { source ->
					val values = convert(source) as? ObjectNode ?: throw InvalidConfigurationException("'<<' must be given mappings, at ${position(source.startMark)}")
					values.properties().filter { !result.has(it.key) }.forEach { result.set(it.key, it.value) }
				}
				return result
			}

			private fun position(mark: Mark): String = "line ${mark.line + 1}, column ${mark.column + 1}"
		}
	}
}
