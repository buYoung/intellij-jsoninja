use std::collections::BTreeSet;
use tree_sitter::Node;
use crate::diagnostics::Diagnostic;
use crate::ir::{PrimitiveKind, TypeReference};
use crate::source::{named_children, span, text};
use super::{list_type, map_type, named_type, nullable_type, primitive_type, unknown_type_with_message};

pub(crate) fn with_arity(name: &str, arity: usize) -> String {
    if arity == 0 { name.to_owned() } else { format!("{name}`{arity}") }
}

// Qualifiers also carry arity: Outer<int>.Inner is not Outer.Inner.
fn reference_name(node: Node<'_>, source: &[u8]) -> String {
    if let (Some(qualifier), Some(name)) = (node.child_by_field_name("qualifier"), node.child_by_field_name("name")) {
        return format!("{}.{}", reference_name(qualifier, source), reference_name(name, source));
    }
    if node.kind() == "alias_qualified_name" && text(node, source).starts_with("global::") {
        if let Some(name) = node.child_by_field_name("name") { return reference_name(name, source); }
    }
    if node.kind() == "generic_name" {
        if let Some(name) = named_children(node).into_iter().find(|n| n.kind() == "identifier") {
            return with_arity(text(name, source).trim_start_matches('@'), type_arguments(node).len());
        }
    }
    text(node, source).trim_start_matches('@').into()
}

fn type_arguments(generic: Node<'_>) -> Vec<Node<'_>> {
    named_children(generic).into_iter().find(|n| n.kind() == "type_argument_list")
        .map(|list| named_children(list).into_iter().filter(|n| !n.is_extra()).collect()).unwrap_or_default()
}

pub(crate) fn parse(node: Node<'_>, source: &[u8], parameters: &BTreeSet<String>, diagnostics: &mut Vec<Diagnostic>, owner: Option<&str>) -> TypeReference {
    let raw = text(node, source).trim();
    if node.kind() == "identifier" && parameters.contains(raw.trim_start_matches('@')) {
        return named_type(raw.trim_start_matches('@').into(), vec![], true, span(node));
    }
    let raw = raw.strip_prefix("global::").filter(|name| name.starts_with("System.")).unwrap_or(raw);
    let primitive = match raw {
        "string" | "char" | "String" | "Char" | "System.String" | "System.Char" => Some(PrimitiveKind::String),
        "bool" | "Boolean" | "System.Boolean" => Some(PrimitiveKind::Boolean),
        "byte" | "sbyte" | "short" | "ushort" | "int" | "uint" | "long" | "ulong" | "nint" | "nuint" | "Int16" | "Int32" | "Int64" | "System.Int16" | "System.Int32" | "System.Int64" | "System.UInt16" | "System.UInt32" | "System.UInt64" => Some(PrimitiveKind::Integer),
        "float" | "double" | "decimal" | "Double" | "Single" | "Decimal" | "System.Double" | "System.Single" | "System.Decimal" => Some(PrimitiveKind::Decimal),
        _ => None,
    };
    if let Some(kind) = primitive { return primitive_type(kind, span(node)); }
    if matches!(node.kind(), "nullable_type" | "array_type") {
        if let Some(inner) = node.child_by_field_name("type") {
            let parsed = parse(inner, source, parameters, diagnostics, owner);
            if node.kind() == "nullable_type" { return nullable_type(parsed, span(node)); }
            if node.child_by_field_name("rank").is_some_and(|rank| text(rank, source).contains(',')) {
                return unknown_type_with_message("csharp.array.rank", "Multidimensional C# arrays need an explicit JSON shape mapping.".into(), node, source, diagnostics, owner);
            }
            return list_type(parsed, span(node));
        }
    }
    let generic = if node.kind() == "generic_name" { Some(node) } else { node.child_by_field_name("name").filter(|n| n.kind() == "generic_name") };
    if let Some(generic) = generic {
        let children = named_children(generic);
        let name = children.iter().find(|n| n.kind() == "identifier").map(|n| text(*n, source)).unwrap_or("");
        let qualifier = node.child_by_field_name("qualifier").map(|n| text(n, source)).unwrap_or("").trim_start_matches("global::");
        let args = type_arguments(generic);
        let mut parsed = args.iter().map(|n| parse(*n, source, parameters, diagnostics, owner)).collect::<Vec<_>>();
        if !matches!(qualifier, "" | "System.Collections.Generic") && !(qualifier == "System" && name == "Nullable") {
            return named_type(reference_name(node, source), parsed, false, span(node));
        }
        match (name, parsed.len()) {
            ("List" | "IList" | "IEnumerable" | "ICollection" | "IReadOnlyList" | "IReadOnlyCollection" | "HashSet", 1) => return list_type(parsed.remove(0), span(node)),
            ("Nullable", 1) => return nullable_type(parsed.remove(0), span(node)),
            ("Dictionary" | "IDictionary" | "IReadOnlyDictionary", 2) => {
                let key = parsed.remove(0); let value = parsed.remove(0);
                if !matches!(key, TypeReference::Primitive { primitive: PrimitiveKind::String, .. }) { diagnostics.push(Diagnostic::warning("csharp.map.key", "JSON keys are strings; other dictionary key types use string samples.", Some(span(node)), owner)); }
                return map_type(key, value, span(node));
            }
            _ => return named_type(reference_name(node, source), parsed, false, span(node)),
        }
    }
    if matches!(raw, "object" | "dynamic" | "Object" | "System.Object") {
        return unknown_type_with_message("csharp.type.unknown", "Object/dynamic values have no concrete JSON shape.".into(), node, source, diagnostics, owner);
    }
    if matches!(node.kind(), "identifier" | "qualified_name" | "alias_qualified_name") {
        return named_type(reference_name(node, source), vec![], false, span(node));
    }
    unknown_type_with_message("csharp.type.unsupported", format!("Unsupported C# type `{raw}`."), node, source, diagnostics, owner)
}
