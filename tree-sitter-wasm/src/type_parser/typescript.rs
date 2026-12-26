use std::collections::BTreeSet;

use tree_sitter::Node;

use crate::diagnostics::Diagnostic;
use crate::ir::{Annotation, Field, PrimitiveKind, TypeReference};
use crate::source::{clean_member_name, has_token, last_path_segment, named_children, named_children_of_kind, span, text};

use super::{
    inline_object_type, list_type, map_type, named_type, nullable_type, primitive_type, union_type,
    unknown_type, unknown_type_with_message,
};

pub(crate) fn parse(
    node: Node<'_>,
    source_bytes: &[u8],
    type_parameter_names: &BTreeSet<String>,
    diagnostics: &mut Vec<Diagnostic>,
    declaration_name: Option<&str>,
) -> TypeReference {
    match node.kind() {
        "type" | "type_annotation" | "parenthesized_type" | "readonly_type" => named_children(node)
            .into_iter()
            .find(|child| !child.is_extra())
            .map(|child_node| parse(child_node, source_bytes, type_parameter_names, diagnostics, declaration_name))
            .unwrap_or_else(|| unknown_type(node, source_bytes)),
        "predefined_type" => parse_predefined_type(node, source_bytes),
        "type_identifier" | "nested_type_identifier" => {
            named_type(
                clean_member_name(text(node, source_bytes)),
                Vec::new(),
                type_parameter_names.contains(text(node, source_bytes)),
                span(node),
            )
        }
        "generic_type" | "extends_clause" => parse_generic_type(
            node,
            source_bytes,
            type_parameter_names,
            diagnostics,
            declaration_name,
        ),
        "array_type" => {
            let element_type_node = named_children(node).into_iter().next();
            element_type_node.map(|child_node| {
                list_type(
                    parse(
                        child_node,
                        source_bytes,
                        type_parameter_names,
                        diagnostics,
                        declaration_name,
                    ),
                    span(node),
                )
            }).unwrap_or_else(|| unknown_type(node, source_bytes))
        }
        "union_type" => parse_union_type(node, source_bytes, type_parameter_names, diagnostics, declaration_name),
        "object_type" => parse_object_type(node, source_bytes, type_parameter_names, diagnostics, declaration_name),
        "literal_type" => parse_literal_type(node, source_bytes, diagnostics, declaration_name),
        "intersection_type" => unknown_type_with_message(
            "typescript.type.intersection",
            "Intersection types are not normalized in the current IR.".to_string(),
            node,
            source_bytes,
            diagnostics,
            declaration_name,
        ),
        "tuple_type" => unknown_type_with_message(
            "typescript.type.tuple",
            "Tuple types are not normalized in the current IR.".to_string(),
            node,
            source_bytes,
            diagnostics,
            declaration_name,
        ),
        "flow_maybe_type" => {
            let inner_type_node = named_children(node).into_iter().next();
            inner_type_node.map(|child_node| {
                nullable_type(
                    parse(
                        child_node,
                        source_bytes,
                        type_parameter_names,
                        diagnostics,
                        declaration_name,
                    ),
                    span(node),
                )
            }).unwrap_or_else(|| unknown_type(node, source_bytes))
        }
        _ => unknown_type_with_message(
            "typescript.type.unsupported",
            format!("Unsupported TypeScript type node `{}`.", node.kind()),
            node,
            source_bytes,
            diagnostics,
            declaration_name,
        ),
    }
}

fn parse_predefined_type(
    node: Node<'_>,
    source_bytes: &[u8],
) -> TypeReference {
    let raw_text = text(node, source_bytes);
    let resolved_primitive_kind = match raw_text {
        "string" => Some(PrimitiveKind::String),
        "number" => Some(PrimitiveKind::Number),
        "boolean" => Some(PrimitiveKind::Boolean),
        _ => None,
    };

    resolved_primitive_kind
        .map(|primitive_kind| primitive_type(primitive_kind, span(node)))
        .unwrap_or(TypeReference::Unknown {
            raw_text: raw_text.to_string(),
            span: span(node),
        })
}

fn parse_generic_type(
    node: Node<'_>,
    source_bytes: &[u8],
    type_parameter_names: &BTreeSet<String>,
    diagnostics: &mut Vec<Diagnostic>,
    declaration_name: Option<&str>,
) -> TypeReference {
    let name_node = node.child_by_field_name("name").or_else(|| node.child_by_field_name("value"));
    let type_arguments_node = node.child_by_field_name("type_arguments");
    let type_arguments = type_arguments_node
        .map(|child_node| {
            named_children(child_node)
                .into_iter()
                .filter(|child| !child.is_extra())
                .map(|type_argument_node| {
                    parse(
                        type_argument_node,
                        source_bytes,
                        type_parameter_names,
                        diagnostics,
                        declaration_name,
                    )
                })
                .collect::<Vec<_>>()
        })
        .unwrap_or_default();
    let name = name_node
        .map(|child_node| clean_member_name(text(child_node, source_bytes)))
        .unwrap_or_else(|| clean_member_name(text(node, source_bytes)));
    let simple_name = last_path_segment(&name);

    match simple_name.as_str() {
        "Array" | "ReadonlyArray" | "Set" => {
            let element_type = type_arguments.into_iter().next().unwrap_or_else(|| unknown_type(node, source_bytes));
            list_type(element_type, span(node))
        }
        // Defer finite Record keys until aliases, enum values and generic arguments are resolved.
        "Record" if type_arguments.len() == 2 && matches!(
            type_arguments.first(),
            Some(TypeReference::Literal { .. } | TypeReference::Named { .. } | TypeReference::Union { .. })
        ) => named_type("#typescript.Record".to_owned(), type_arguments, false, span(node)),
        "Record" | "Map" => {
            let mut type_argument_iter = type_arguments.into_iter();
            let key_type = type_argument_iter.next().unwrap_or_else(|| unknown_type(node, source_bytes));
            let value_type = type_argument_iter.next().unwrap_or_else(|| unknown_type(node, source_bytes));
            map_type(key_type, value_type, span(node))
        }
        _ => named_type(
            simple_name.clone(),
            type_arguments,
            type_parameter_names.contains(&simple_name),
            span(node),
        ),
    }
}

fn parse_union_type(
    node: Node<'_>,
    source_bytes: &[u8],
    type_parameter_names: &BTreeSet<String>,
    diagnostics: &mut Vec<Diagnostic>,
    declaration_name: Option<&str>,
) -> TypeReference {
    // A union is a nested binary tree. Only null allows a JSON null; undefined is not a JSON value.
    let mut pending = vec![node];
    let mut members = Vec::new();
    let mut contains_null = false;
    let mut undefined = None;
    while let Some(member) = pending.pop() {
        if member.is_extra() {
            continue;
        }
        if matches!(member.kind(), "union_type" | "parenthesized_type") {
            pending.extend(named_children(member).into_iter().rev());
            continue;
        }
        match text(member, source_bytes).trim() {
            "null" => contains_null = true,
            "undefined" => undefined = Some(member),
            _ => members.push(parse(member, source_bytes, type_parameter_names, diagnostics, declaration_name)),
        }
    }
    if members.is_empty() && !contains_null {
        return unknown_type(undefined.unwrap_or(node), source_bytes);
    }
    let normalized_union = union_type(members, span(node));
    if contains_null {
        nullable_type(normalized_union, span(node))
    } else {
        normalized_union
    }
}

impl Field {
    pub(crate) fn from_typescript_property(
        node: Node<'_>,
        source_bytes: &[u8],
        type_parameter_names: &BTreeSet<String>,
        diagnostics: &mut Vec<Diagnostic>,
        declaration_name: Option<&str>,
        annotations: Vec<Annotation>,
    ) -> Option<Self> {
        let Some(name_node) = node.child_by_field_name("name") else {
            diagnostics.push(Diagnostic::warning(
                "typescript.object_type.property_name_missing",
                "Object type property is missing a name.",
                Some(span(node)),
                declaration_name,
            ));
            return None;
        };
        let raw_name = text(name_node, source_bytes);
        let name = decode_string(raw_name).unwrap_or_else(|| clean_member_name(raw_name));
        let type_reference = if let Some(annotation) = node.child_by_field_name("type") {
            let reference = parse(annotation, source_bytes, type_parameter_names, diagnostics, declaration_name);
            if matches!(&reference, TypeReference::Unknown { raw_text, .. } if raw_text == "undefined") {
                return None;
            }
            reference
        } else {
            unknown_type(node, source_bytes)
        };
        Some(Self {
            name: name.clone(),
            source_name: name,
            optional: has_token(node, "?"),
            span: span(node),
            annotations,
            type_reference,
        })
    }
}

fn parse_object_type(
    node: Node<'_>,
    source_bytes: &[u8],
    type_parameter_names: &BTreeSet<String>,
    diagnostics: &mut Vec<Diagnostic>,
    declaration_name: Option<&str>,
) -> TypeReference {
    let fields = named_children_of_kind(node, "property_signature")
        .into_iter()
        .filter_map(|property| Field::from_typescript_property(
            property,
            source_bytes,
            type_parameter_names,
            diagnostics,
            declaration_name,
            Vec::new(),
        ))
        .collect();

    for unsupported_member_node in named_children(node)
        .into_iter()
        .filter(|child_node| child_node.kind() != "property_signature")
    {
        diagnostics.push(Diagnostic::warning(
            "typescript.object_type.member_unsupported",
            format!(
                "Unsupported object type member `{}` was ignored.",
                unsupported_member_node.kind()
            ),
            Some(span(unsupported_member_node)),
            declaration_name,
        ));
    }

    inline_object_type(fields, span(node))
}

fn parse_literal_type(
    node: Node<'_>,
    source_bytes: &[u8],
    diagnostics: &mut Vec<Diagnostic>,
    declaration_name: Option<&str>,
) -> TypeReference {
    let raw = text(node, source_bytes).trim();
    let literal = match raw {
        "true" | "false" => Some((PrimitiveKind::Boolean, raw.to_owned())),
        "undefined" => return unknown_type(node, source_bytes),
        "null" => return unknown_type_with_message(
            "typescript.literal_type.nullish",
            "Nullish literal types are only normalized inside union types.".to_string(),
            node,
            source_bytes,
            diagnostics,
            declaration_name,
        ),
        _ if raw.starts_with(['"', '\'']) => decode_string(raw).map(|value| (PrimitiveKind::String, value)),
        _ => parse_number_literal(raw),
    };
    match literal {
        Some((primitive, literal_value)) => TypeReference::Literal { primitive, literal_value, span: span(node) },
        None => unknown_type(node, source_bytes),
    }
}

fn parse_number_literal(raw: &str) -> Option<(PrimitiveKind, String)> {
    let normalized = raw.replace('_', "");
    let magnitude = normalized.trim_start_matches(['-', '+']).trim_start();
    let radix = match magnitude.get(..2) {
        Some("0x" | "0X") => Some(16),
        Some("0o" | "0O") => Some(8),
        Some("0b" | "0B") => Some(2),
        _ => None,
    };
    let sign = if normalized.starts_with('-') { "-" } else { "" };
    if let Some(radix) = radix {
        let number = u64::from_str_radix(&magnitude[2..], radix).ok()?;
        return Some((PrimitiveKind::Integer, format!("{sign}{number}")));
    }
    if magnitude.parse::<u64>().is_ok() {
        return Some((PrimitiveKind::Integer, format!("{sign}{magnitude}")));
    }
    let number = magnitude.parse::<f64>().ok()?;
    number.is_finite().then(|| (PrimitiveKind::Number, format!("{sign}{magnitude}")))
}

fn decode_string(raw: &str) -> Option<String> {
    let quote = raw.chars().next()?;
    if !matches!(quote, '\'' | '"') {
        return None;
    }
    let content = raw.strip_prefix(quote)?.strip_suffix(quote)?;
    if !content.contains('\\') {
        return Some(content.to_owned());
    }

    // ECMAScript \uXXXX escapes are UTF-16 units, including the halves of surrogate pairs.
    let mut units = Vec::new();
    let mut chars = content.chars().peekable();
    while let Some(c) = chars.next() {
        let decoded = if c != '\\' {
            c
        } else {
            match chars.next()? {
                'n' => '\n', 'r' => '\r', 't' => '\t', '0' => '\0',
                'b' => '\u{8}', 'v' => '\u{b}', 'f' => '\u{c}',
                '\n' | '\u{2028}' | '\u{2029}' => continue,
                '\r' => {
                    chars.next_if_eq(&'\n');
                    continue;
                }
                'u' if chars.next_if_eq(&'{').is_some() => {
                    let digits: String = chars.by_ref().take_while(|&c| c != '}').collect();
                    char::from_u32(u32::from_str_radix(&digits, 16).ok()?)?
                }
                escape @ ('u' | 'x') => {
                    let width = if escape == 'u' { 4 } else { 2 };
                    let digits = (0..width).map(|_| chars.next()).collect::<Option<String>>()?;
                    units.push(u16::from_str_radix(&digits, 16).ok()?);
                    continue;
                }
                other => other,
            }
        };
        units.extend_from_slice(decoded.encode_utf16(&mut [0; 2]));
    }
    String::from_utf16(&units).ok()
}
