use std::collections::BTreeSet;

use tree_sitter::Node;

use crate::diagnostics::Diagnostic;
use crate::ir::{PrimitiveKind, TypeReference};
use crate::source::{last_path_segment, named_children, span, text, text_owned};

use super::{
    list_type, map_type, named_type, nullable_type, primitive_type, split_top_level, unknown_type,
    unknown_type_with_message,
};

pub(crate) fn parse(
    node: Node<'_>,
    source_bytes: &[u8],
    type_parameter_names: &BTreeSet<String>,
    diagnostics: &mut Vec<Diagnostic>,
    declaration_name: Option<&str>,
) -> crate::ir::TypeReference {
    match node.kind() {
        "type" | "nullable_type" | "parenthesized_type" | "type_projection" => {
            let inner_type_node = named_children(node).into_iter().find(|child| {
                !child.is_extra() && !matches!(child.kind(), "type_modifiers" | "variance_modifier")
            });
            let Some(inner_node) = inner_type_node else {
                return parse_text_fallback(text(node, source_bytes), type_parameter_names, span(node));
            };
            let mut inner = parse(inner_node, source_bytes, type_parameter_names, diagnostics, declaration_name);
            if node.kind() != "nullable_type" {
                return inner;
            }
            // The existing IR includes the question mark in a nullable primitive's span.
            if let TypeReference::Primitive { span: primitive_span, .. } = &mut inner {
                *primitive_span = span(node);
            }
            nullable_type(inner, span(node))
        }
        "user_type" | "non_nullable_type" => parse_user_type(
            node,
            source_bytes,
            type_parameter_names,
            diagnostics,
            declaration_name,
        ),
        "function_type" => unknown_type_with_message(
            "kotlin.type.function",
            "Function types are not normalized in the current IR.".to_string(),
            node,
            source_bytes,
            diagnostics,
            declaration_name,
        ),
        _ => unknown_type_with_message(
            "kotlin.type.unsupported",
            format!("Unsupported Kotlin type node `{}`.", node.kind()),
            node,
            source_bytes,
            diagnostics,
            declaration_name,
        ),
    }
}

fn parse_user_type(
    node: Node<'_>,
    source_bytes: &[u8],
    type_parameter_names: &BTreeSet<String>,
    diagnostics: &mut Vec<Diagnostic>,
    declaration_name: Option<&str>,
) -> crate::ir::TypeReference {
    let full_name = text_owned(node, source_bytes).replace(' ', "");
    let base_name = strip_generic_type_arguments(&full_name);
    let simple_name = last_path_segment(&base_name);
    let type_arguments = named_children(node)
        .into_iter()
        .find(|child_node| child_node.kind() == "type_arguments")
        .map(|type_arguments_node| {
            named_children(type_arguments_node)
                .into_iter()
                .filter(|child_node| child_node.kind() == "type_projection")
                .map(|type_projection_node| {
                    parse(
                        type_projection_node,
                        source_bytes,
                        type_parameter_names,
                        diagnostics,
                        declaration_name,
                    )
                })
                .collect::<Vec<_>>()
        })
        .unwrap_or_default();

    match simple_name.as_str() {
        "Array" | "List" | "MutableList" | "Set" | "MutableSet" | "Collection" | "Iterable" | "Sequence" => {
            let element_type = type_arguments.into_iter().next().unwrap_or_else(|| unknown_type(node, source_bytes));
            list_type(element_type, span(node))
        }
        "Map" | "MutableMap" => {
            let mut type_argument_iter = type_arguments.into_iter();
            let key_type = type_argument_iter.next().unwrap_or_else(|| unknown_type(node, source_bytes));
            let value_type = type_argument_iter.next().unwrap_or_else(|| unknown_type(node, source_bytes));
            map_type(key_type, value_type, span(node))
        }
        _ => parse_named_or_primitive(
            &base_name,
            type_arguments,
            type_parameter_names,
            span(node),
        ),
    }
}

fn strip_generic_type_arguments(raw_text: &str) -> String {
    raw_text
        .split_once('<')
        .map(|(base_name, _)| base_name)
        .unwrap_or(raw_text)
        .trim()
        .to_string()
}

fn parse_named_or_primitive(
    raw_name: &str,
    type_arguments: Vec<crate::ir::TypeReference>,
    type_parameter_names: &BTreeSet<String>,
    type_span: crate::ir::Span,
) -> crate::ir::TypeReference {
    let simple_name = last_path_segment(raw_name);
    let array_element = match simple_name.as_str() {
        "ByteArray" | "ShortArray" | "IntArray" | "LongArray"
        | "UByteArray" | "UShortArray" | "UIntArray" | "ULongArray" => Some(PrimitiveKind::Integer),
        "FloatArray" | "DoubleArray" => Some(PrimitiveKind::Decimal),
        "BooleanArray" => Some(PrimitiveKind::Boolean),
        "CharArray" => Some(PrimitiveKind::String),
        _ => None,
    };
    if let Some(kind) = array_element {
        return list_type(primitive_type(kind, type_span.clone()), type_span);
    }
    let primitive_kind = match simple_name.as_str() {
        "String" | "Char" => Some(PrimitiveKind::String),
        "Boolean" => Some(PrimitiveKind::Boolean),
        "BigInteger" if raw_name == "java.math.BigInteger" ||
            (raw_name == "BigInteger" && !type_parameter_names.contains(raw_name)) => Some(PrimitiveKind::Integer),
        "Byte" | "Short" | "Int" | "Long" | "UByte" | "UShort" | "UInt" | "ULong" => {
            Some(PrimitiveKind::Integer)
        }
        "Float" | "Double" => Some(PrimitiveKind::Decimal),
        "Number" => Some(PrimitiveKind::Number),
        _ => None,
    };

    primitive_kind
        .map(|resolved_primitive_kind| primitive_type(resolved_primitive_kind, type_span.clone()))
        .unwrap_or_else(|| {
            named_type(
                simple_name.clone(),
                type_arguments,
                type_parameter_names.contains(&simple_name),
                type_span,
            )
        })
}

fn parse_text_fallback(
    raw_text: &str,
    type_parameter_names: &BTreeSet<String>,
    type_span: crate::ir::Span,
) -> crate::ir::TypeReference {
    let normalized_text = raw_text.trim();
    if normalized_text.ends_with('?') {
        return nullable_type(
            parse_text_fallback(normalized_text.trim_end_matches('?'), type_parameter_names, type_span.clone()),
            type_span,
        );
    }

    if normalized_text.ends_with('>') && normalized_text.contains('<') {
        let generic_start_index = normalized_text.find('<').unwrap_or(0);
        let raw_name = &normalized_text[..generic_start_index];
        let generic_arguments_text = &normalized_text[generic_start_index + 1..normalized_text.len() - 1];
        let generic_arguments = split_top_level(generic_arguments_text, ',')
            .into_iter()
            .map(|argument_text| parse_text_fallback(&argument_text, type_parameter_names, type_span.clone()))
            .collect::<Vec<_>>();

        match last_path_segment(raw_name).as_str() {
            "Array" | "List" | "MutableList" | "Set" | "MutableSet" | "Collection" | "Iterable" | "Sequence" => {
                return list_type(
                    generic_arguments.into_iter().next().unwrap_or_else(|| {
                        parse_named_or_primitive("Any", Vec::new(), type_parameter_names, type_span.clone())
                    }),
                    type_span,
                );
            }
            "Map" | "MutableMap" => {
                let mut generic_argument_iter = generic_arguments.into_iter();
                return map_type(
                    generic_argument_iter.next().unwrap_or_else(|| {
                        parse_named_or_primitive("Any", Vec::new(), type_parameter_names, type_span.clone())
                    }),
                    generic_argument_iter.next().unwrap_or_else(|| {
                        parse_named_or_primitive("Any", Vec::new(), type_parameter_names, type_span.clone())
                    }),
                    type_span,
                );
            }
            _ => {
                return parse_named_or_primitive(
                    raw_name,
                    generic_arguments,
                    type_parameter_names,
                    type_span,
                );
            }
        }
    }

    parse_named_or_primitive(normalized_text, Vec::new(), type_parameter_names, type_span)
}

#[cfg(all(test, feature = "language-grammars"))]
#[test]
fn kotlin_generated_big_integer_fields_parse_back_as_integers() {
    use crate::analyzer::analyze_source;
    use crate::language::SupportedLanguage;

    let result = analyze_source(SupportedLanguage::Kotlin,
        "data class Root(val id: java.math.BigInteger, val huge: List<java.math.BigInteger>)\n",
    ).unwrap();
    assert!(result.diagnostics.is_empty(), "{result:?}");
    let fields = &result.declarations[0].fields;
    assert!(matches!(fields[0].type_reference, TypeReference::Primitive { primitive: PrimitiveKind::Integer, .. }));
    assert!(matches!(&fields[1].type_reference, TypeReference::List { element_type, .. }
        if matches!(element_type.as_ref(), TypeReference::Primitive { primitive: PrimitiveKind::Integer, .. })));
}
