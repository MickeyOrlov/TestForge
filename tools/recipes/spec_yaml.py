"""Convert one bundled OpenAPI YAML document to JSON without object constructors."""
import json
import re

from _yaml.composer import Composer
from _yaml.error import YAMLError
from _yaml.nodes import MappingNode, ScalarNode, SequenceNode
from _yaml.parser import Parser
from _yaml.reader import Reader
from _yaml.resolver import BaseResolver
from _yaml.scanner import Scanner


class Document(Reader, Scanner, Parser, Composer, BaseResolver):
    def __init__(self, source):
        Reader.__init__(self, source)
        Scanner.__init__(self)
        Parser.__init__(self)
        Composer.__init__(self)
        BaseResolver.__init__(self)

    def compose_node(self, parent, index):
        if getattr(self.peek_event(), "tag", None) is not None:
            raise ValueError("Explicit YAML tags are not supported")
        return super().compose_node(parent, index)


def convert(source):
    # Bound expanded aliases, including recursive anchors.
    remaining = 16 * 1024 * 1024

    def visit(node, depth=0):
        nonlocal remaining
        remaining -= 32 + (len(node.value) if isinstance(node, ScalarNode) else 0)
        if remaining < 0 or depth > 100:
            raise ValueError("OpenAPI YAML exceeds expansion or depth limit")
        if isinstance(node, MappingNode):
            result = {}
            for key, value in node.value:
                if not isinstance(key, ScalarNode) or key.value in result or key.value == "<<":
                    raise ValueError("Expected unique scalar OpenAPI keys without YAML merges")
                remaining -= len(key.value)
                result[key.value] = visit(value, depth + 1)
            return result
        if isinstance(node, SequenceNode):
            return [visit(item, depth + 1) for item in node.value]
        value = node.value
        if node.style is None:
            if value.lower() in ("", "~", "null"):
                return None
            if value.lower() in ("true", "false"):
                return value.lower() == "true"
            if re.fullmatch(r"-?(?:0|[1-9][0-9]*)(?:[.][0-9]+)?(?:[eE][+-]?[0-9]+)?", value):
                return json.loads(value)
        return value

    try:
        root = Document(source).get_single_node()
        if not isinstance(root, MappingNode):
            raise ValueError("Expected one OpenAPI YAML mapping")
        return json.dumps(visit(root), allow_nan=False)
    except (YAMLError, RecursionError):
        raise ValueError("Invalid or overly nested OpenAPI YAML") from None
