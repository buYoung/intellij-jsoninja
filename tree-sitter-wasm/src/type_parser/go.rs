use std::collections::BTreeSet;

use tree_sitter::Node;

use crate::diagnostics::Diagnostic;
use crate::ir::{Annotation, Field, PrimitiveKind, TypeReference};
use crate::source::{has_token, last_path_segment, named_children, named_children_of_kind, span, text, text_owned};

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
        "_type" | "type_elem" | "type_constraint" => named_children(node)
            .into_iter()
            .next()
            .map(|child_node| parse(child_node, source_bytes, type_parameter_names, diagnostics, declaration_name))
            .unwrap_or_else(|| unknown_type(node, source_bytes)),
        "type_identifier" | "qualified_type" => {
            parse_named_or_primitive(text(node, source_bytes), Vec::new(), type_parameter_names, span(node))
        }
        "generic_type" => {
            let base_type_node = node.child_by_field_name("type");
            let type_arguments_node = node.child_by_field_name("type_arguments");
            let type_arguments = type_arguments_node
                .map(|child_node| {
                    named_children(child_node)
                        .into_iter()
                        .map(|type_element_node| {
                            parse(
                                type_element_node,
                                source_bytes,
                                type_parameter_names,
                                diagnostics,
                                declaration_name,
                            )
                        })
                        .collect::<Vec<_>>()
                })
                .unwrap_or_default();
            let base_name = base_type_node
                .map(|child_node| text_owned(child_node, source_bytes))
                .unwrap_or_else(|| text_owned(node, source_bytes));
            named_type(
                last_path_segment(&base_name),
                type_arguments,
                type_parameter_names.contains(&last_path_segment(&base_name)),
                span(node),
            )
        }
        "pointer_type" => {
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
        "slice_type" | "array_type" => {
            let element_type_node = node.child_by_field_name("element")
                .or_else(|| named_children(node).into_iter().last());
            element_type_node.map(|child_node| {
                if node.kind() == "slice_type" && matches!(text(child_node, source_bytes), "byte" | "uint8") {
                    // encoding/json writes byte slices as Base64, regardless of the field name.
                    return TypeReference::Literal {
                        primitive: PrimitiveKind::String,
                        literal_value: "AQ==".into(),
                        span: span(node),
                    };
                }
                if node.kind() == "array_type" {
                    diagnostics.push(Diagnostic::warning(
                        "go.array.length_ignored",
                        "Fixed-length Go arrays are sampled as lists without a length constraint.",
                        Some(span(node)),
                        declaration_name,
                    ));
                }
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
        "map_type" => {
            let key_type = node.child_by_field_name("key")
                .map(|child_node| parse(child_node, source_bytes, type_parameter_names, diagnostics, declaration_name))
                .unwrap_or_else(|| unknown_type(node, source_bytes));
            let value_type = node.child_by_field_name("value")
                .map(|child_node| parse(child_node, source_bytes, type_parameter_names, diagnostics, declaration_name))
                .unwrap_or_else(|| unknown_type(node, source_bytes));
            map_type(key_type, value_type, span(node))
        }
        "struct_type" => parse_inline_struct(node, source_bytes, type_parameter_names, diagnostics, declaration_name),
        "interface_type" => parse_interface_type(node, source_bytes, type_parameter_names, diagnostics, declaration_name),
        "binary_expression" => parse_binary_expression(node, source_bytes, type_parameter_names, diagnostics, declaration_name),
        "negated_type" => named_children(node)
            .into_iter()
            .next()
            .map(|child_node| parse(child_node, source_bytes, type_parameter_names, diagnostics, declaration_name))
            .unwrap_or_else(|| unknown_type(node, source_bytes)),
        _ => unknown_type_with_message(
            "go.type.unsupported",
            format!("Unsupported Go type node `{}`.", node.kind()),
            node,
            source_bytes,
            diagnostics,
            declaration_name,
        ),
    }
}

fn parse_named_or_primitive(
    raw_name: &str,
    type_arguments: Vec<TypeReference>,
    type_parameter_names: &BTreeSet<String>,
    type_span: crate::ir::Span,
) -> TypeReference {
    let simple_name = last_path_segment(raw_name);
    let primitive_kind = match simple_name.as_str() {
        "string" => Some(PrimitiveKind::String),
        "bool" => Some(PrimitiveKind::Boolean),
        "int" | "int8" | "int16" | "int32" | "int64" | "uint" | "uint8" | "uint16" | "uint32" | "uint64" | "uintptr" | "byte" | "rune" => {
            Some(PrimitiveKind::Integer)
        }
        "float32" | "float64" => Some(PrimitiveKind::Decimal),
        "complex64" | "complex128" => Some(PrimitiveKind::Number),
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

fn parse_inline_struct(
    node: Node<'_>,
    source_bytes: &[u8],
    type_parameter_names: &BTreeSet<String>,
    diagnostics: &mut Vec<Diagnostic>,
    declaration_name: Option<&str>,
) -> TypeReference {
    let field_nodes = named_children(node)
        .into_iter()
        .find(|child_node| child_node.kind() == "field_declaration_list")
        .map(named_children)
        .unwrap_or_default();
    let mut fields = Vec::new();

    for field_declaration_node in field_nodes {
        if field_declaration_node.kind() != "field_declaration" {
            continue;
        }
        let annotations = extract_go_tag_annotations(field_declaration_node, source_bytes);
        let Some(names) = go_json_field_source_name(field_declaration_node, source_bytes, annotations) else {
            continue;
        };
        if names.is_promoted() {
            diagnostics.push(Diagnostic::warning(
                "go.inline_struct.embedded_field_ignored",
                "Embedded struct fields are ignored in inline object normalization.",
                Some(span(field_declaration_node)),
                declaration_name,
            ));
            continue;
        }
        let type_reference = field_declaration_node.child_by_field_name("type")
            .map(|child_node| parse(child_node, source_bytes, type_parameter_names, diagnostics, declaration_name))
            .unwrap_or_else(|| unknown_type(field_declaration_node, source_bytes));
        fields.extend(names.into_fields(field_declaration_node, type_reference));
    }

    inline_object_type(fields, span(node))
}

fn parse_interface_type(
    node: Node<'_>,
    source_bytes: &[u8],
    type_parameter_names: &BTreeSet<String>,
    diagnostics: &mut Vec<Diagnostic>,
    declaration_name: Option<&str>,
) -> TypeReference {
    let mut type_members = Vec::new();
    let mut contains_method_member = false;

    for child_node in named_children(node) {
        match child_node.kind() {
            "type_elem" => {
                type_members.push(parse(
                    child_node,
                    source_bytes,
                    type_parameter_names,
                    diagnostics,
                    declaration_name,
                ));
            }
            "method_elem" => {
                contains_method_member = true;
            }
            _ => {}
        }
    }

    if contains_method_member {
        return unknown_type_with_message(
            "go.interface.methods_unsupported",
            "Go interface methods are not normalized into the current IR type model.".to_string(),
            node,
            source_bytes,
            diagnostics,
            declaration_name,
        );
    }

    if type_members.is_empty() {
        return unknown_type(node, source_bytes);
    }

    union_type(type_members, span(node))
}

fn parse_binary_expression(
    node: Node<'_>,
    source_bytes: &[u8],
    type_parameter_names: &BTreeSet<String>,
    diagnostics: &mut Vec<Diagnostic>,
    declaration_name: Option<&str>,
) -> TypeReference {
    if !text(node, source_bytes).contains('|') {
        return unknown_type_with_message(
            "go.binary_expression.unsupported",
            "Only union-style binary expressions are normalized inside Go type constraints.".to_string(),
            node,
            source_bytes,
            diagnostics,
            declaration_name,
        );
    }

    let left_type = node.child_by_field_name("left")
        .map(|child_node| parse(child_node, source_bytes, type_parameter_names, diagnostics, declaration_name))
        .unwrap_or_else(|| unknown_type(node, source_bytes));
    let right_type = node.child_by_field_name("right")
        .map(|child_node| parse(child_node, source_bytes, type_parameter_names, diagnostics, declaration_name))
        .unwrap_or_else(|| unknown_type(node, source_bytes));

    union_type(vec![left_type, right_type], span(node))
}

pub(crate) fn extract_go_tag_annotations(
    node: Node<'_>,
    source_bytes: &[u8],
) -> Vec<Annotation> {
    let Some(tag_node) = node.child_by_field_name("tag") else {
        return Vec::new();
    };
    let raw = text(tag_node, source_bytes);
    let tag = if let Some(inner) = raw.strip_prefix('`').and_then(|value| value.strip_suffix('`')) {
        inner.replace('\r', "")
    } else {
        decode_go_string(raw).unwrap_or_default()
    };
    let mut remaining = tag.trim_start_matches(' ');
    let mut annotations = Vec::new();
    while let Some((key, value)) = remaining.split_once(':') {
        if key.is_empty() || key.contains(|c: char| c <= ' ' || c == '"' || c == '\x7f') {
            break;
        }
        let Some(content) = value.strip_prefix('"') else { break };
        let mut chars = content.char_indices();
        let mut end = None;
        while let Some((index, ch)) = chars.next() {
            match ch {
                '\\' => { chars.next(); }
                '"' => { end = Some(index + 1); break; }
                _ => {}
            }
        }
        let Some(end) = end else { break };
        annotations.push(Annotation {
            name: key.to_string(),
            text: remaining[..remaining.len() - content.len() + end].to_string(),
            span: span(tag_node),
        });
        remaining = content[end..].trim_start_matches(' ');
    }
    annotations
}

pub(crate) struct GoJsonFieldNames {
    names: Vec<(String, String)>,
    annotations: Vec<Annotation>,
    optional: bool,
    quoted: bool,
}

impl GoJsonFieldNames {
    pub(crate) fn is_promoted(&self) -> bool {
        self.names.is_empty()
    }

    pub(crate) fn into_fields(self, node: Node<'_>, mut field_type: TypeReference) -> Vec<Field> {
        // The grammar puts an embedded pointer's '*' on the declaration, not the type.
        if has_token(node, "*") {
            field_type = nullable_type(field_type, span(node));
        }
        if self.quoted {
            let scalar = match &mut field_type {
                TypeReference::Nullable { wrapped_type, .. } => wrapped_type.as_mut(),
                other => other,
            };
            if let TypeReference::Primitive { primitive, span } = scalar {
                // The tag wraps the scalar's JSON encoding, including a string's own quotes.
                let encoded = match primitive {
                    PrimitiveKind::Integer | PrimitiveKind::Number => "1",
                    PrimitiveKind::Decimal => "1.0",
                    PrimitiveKind::Boolean => "true",
                    PrimitiveKind::String => r#""value""#,
                };
                *scalar = TypeReference::Literal {
                    primitive: PrimitiveKind::String,
                    literal_value: encoded.into(),
                    span: span.clone(),
                };
            }
        }
        self.names.into_iter().map(|(name, source_name)| Field {
            name,
            source_name,
            optional: self.optional,
            span: span(node),
            annotations: self.annotations.clone(),
            type_reference: field_type.clone(),
        }).collect()
    }
}

// None skips the declaration; an empty name list promotes an unnamed embedded field.
pub(crate) fn go_json_field_source_name(
    node: Node<'_>,
    source_bytes: &[u8],
    annotations: Vec<Annotation>,
) -> Option<GoJsonFieldNames> {
    let tag = annotations.iter().find(|annotation| annotation.name == "json")
        .and_then(|annotation| annotation.text.strip_prefix("json:"))
        .and_then(decode_go_string)
        .unwrap_or_default();
    if tag == "-" {
        return None;
    }
    let mut parts = tag.split(',');
    let rename = parts.next().filter(|name| !name.is_empty() && name.chars().all(|c| {
        c.is_alphanumeric() || "!#$%&()*+-./:;<=>?@[]^_{|}~ ".contains(c)
    }));
    let mut optional = false;
    let mut quoted = false;
    for option in parts {
        match option {
            "omitempty" | "omitzero" => optional = true,
            "string" => quoted = true,
            _ => {}
        }
    }

    let identifiers = named_children_of_kind(node, "field_identifier");
    let mut names = Vec::new();
    if identifiers.is_empty() {
        if let Some(json_name) = rename {
            let type_node = node.child_by_field_name("type")?;
            let base = type_node.child_by_field_name("type").unwrap_or(type_node);
            names.push((last_path_segment(text(base, source_bytes)), json_name.to_string()));
        }
    } else {
        for identifier in identifiers {
            let name = text(identifier, source_bytes);
            if name.chars().next().is_some_and(char::is_uppercase) {
                let source_name = rename.map(str::to_string).unwrap_or_else(|| default_go_json_field_name(name));
                names.push((name.to_string(), source_name));
            }
        }
        if names.is_empty() {
            return None;
        }
    }
    Some(GoJsonFieldNames { names, annotations, optional, quoted })
}

fn default_go_json_field_name(field_name: &str) -> String {
    let mut characters = field_name.chars().collect::<Vec<_>>();
    let leading_uppercase_count = characters
        .iter()
        .take_while(|character| character.is_ascii_uppercase())
        .count();

    if leading_uppercase_count == 0 {
        return field_name.to_string();
    }

    let lowercase_count = if leading_uppercase_count > 1 &&
        leading_uppercase_count < characters.len() &&
        characters[leading_uppercase_count].is_ascii_lowercase()
    {
        leading_uppercase_count - 1
    } else {
        leading_uppercase_count
    };

    characters
        .iter_mut()
        .take(lowercase_count)
        .for_each(|character| character.make_ascii_lowercase());
    characters.into_iter().collect()
}

// Go permits byte escapes (including octal) as well as Unicode code points.
fn decode_go_string(raw: &str) -> Option<String> {
    let mut input = raw.strip_prefix('"')?.strip_suffix('"')?.as_bytes();
    let mut decoded = Vec::with_capacity(input.len());
    while let Some((&byte, rest)) = input.split_first() {
        input = rest;
        if byte != b'\\' {
            decoded.push(byte);
            continue;
        }
        let (&escape, rest) = input.split_first()?;
        input = rest;
        match escape {
            b'"' | b'\\' => decoded.push(escape),
            b'a' => decoded.push(7),
            b'b' => decoded.push(8),
            b'f' => decoded.push(12),
            b'n' => decoded.push(b'\n'),
            b'r' => decoded.push(b'\r'),
            b't' => decoded.push(b'\t'),
            b'v' => decoded.push(11),
            b'x' | b'0'..=b'7' => {
                let digits = std::str::from_utf8(input.get(..2)?).ok()?;
                let radix = if escape == b'x' { 16 } else { 8 };
                let prefix = if escape == b'x' { 0 } else { (escape - b'0').checked_mul(64)? };
                decoded.push(prefix + u8::from_str_radix(digits, radix).ok()?);
                input = &input[2..];
            }
            b'u' | b'U' => {
                let len = if escape == b'u' { 4 } else { 8 };
                let digits = std::str::from_utf8(input.get(..len)?).ok()?;
                let ch = char::from_u32(u32::from_str_radix(digits, 16).ok()?)?;
                decoded.extend_from_slice(ch.encode_utf8(&mut [0; 4]).as_bytes());
                input = &input[len..];
            }
            _ => return None,
        }
    }
    String::from_utf8(decoded).ok()
}

#[cfg(all(test, feature = "language-grammars"))]
#[test]
fn go_json_string_tags_and_byte_slices_use_decodable_wire_literals() {
    use crate::analyzer::analyze_source;
    use crate::language::SupportedLanguage;

    let result = analyze_source(SupportedLanguage::Go, r#"package p
        type Root struct {
            Age int `json:"age,string"`
            Ratio float64 `json:",string"`
            Enabled *bool `json:",string"`
            Name string `json:",string"`
            Data []byte
            Bytes []uint8 `json:",string"`
        }
    "#).unwrap();
    assert!(result.diagnostics.is_empty(), "{result:?}");
    let fields = &result.declarations[0].fields;
    let literal = |ty: &TypeReference, expected: &str| {
        assert!(matches!(ty, TypeReference::Literal { primitive: PrimitiveKind::String, literal_value, .. }
            if literal_value == expected), "{ty:?}");
    };
    literal(&fields[0].type_reference, "1");
    literal(&fields[1].type_reference, "1.0");
    let TypeReference::Nullable { wrapped_type, .. } = &fields[2].type_reference else { panic!("expected pointer") };
    literal(wrapped_type, "true");
    literal(&fields[3].type_reference, r#""value""#);
    literal(&fields[4].type_reference, "AQ==");
    literal(&fields[5].type_reference, "AQ==");
}
