use std::collections::{BTreeMap, BTreeSet};

use tree_sitter::Node;

use crate::diagnostics::Diagnostic;
use crate::ir::{Declaration, DeclarationKind, Field, TypeParameter};
use crate::language::SupportedLanguage;
use crate::source::{named_children, named_children_of_kind, span, text, text_owned};
use crate::type_parser;

use super::walk_nodes;

pub(crate) fn analyze(
    root_node: Node<'_>,
    source_bytes: &[u8],
    diagnostics: &mut Vec<Diagnostic>,
) -> Vec<Declaration> {
    let mut declarations = Vec::new();
    walk_nodes(root_node, &mut |node| match node.kind() {
        "type_spec" => declarations.push(parse_type_spec(node, source_bytes, diagnostics)),
        "type_alias" => declarations.push(parse_type_alias(node, source_bytes, diagnostics)),
        _ => {}
    });
    restore_codec_keys(root_node, source_bytes, &mut declarations);
    declarations
}

// JSONinja emits a MarshalJSON map when a key (e.g. "" or a quoted name) cannot be a Go tag.
// Only use a complete, unambiguous field mapping. Never evaluate user-supplied Go expressions.
fn restore_codec_keys(root: Node<'_>, source: &[u8], declarations: &mut [Declaration]) {
    let mut mappings = BTreeMap::new();
    for method in named_children_of_kind(root, "method_declaration") {
        let field = |name| method.child_by_field_name(name).map(|node| text(node, source));
        if field("name") != Some("MarshalJSON") { continue; }
        let Some(receiver) = field("receiver")
            .and_then(|r| r.strip_prefix("(value ")?.strip_suffix(')')) else { continue };
        let Some(body) = method.child_by_field_name("body") else { continue };
        let code = text(body, source);
        if !code.contains("fields := make(map[string]any)") || !code.contains("return json.Marshal(fields)") {
            continue;
        }
        let mut keys = BTreeMap::new();
        let mut complete = true;
        walk_nodes(body, &mut |node| {
            if node.kind() != "assignment_statement" { return; }
            let left = node.child_by_field_name("left").map(|n| text(n, source));
            let right = node.child_by_field_name("right").map(|n| text(n, source));
            let key = left.and_then(|s| s.strip_prefix("fields[")?.strip_suffix(']'))
                .and_then(|s| serde_json::from_str::<String>(s).ok());
            let name = right.and_then(|s| s.strip_prefix("value."));
            if let (Some(name), Some(key)) = (name, key) {
                complete &= keys.insert(name, key).is_none();
            } else {
                complete = false;
            }
        });
        if complete { mappings.insert(receiver, keys); }
    }
    for declaration in declarations {
        let Some(mut keys) = mappings.remove(declaration.name.as_str()) else { continue };
        if keys.len() == declaration.fields.len() &&
            declaration.fields.iter().all(|f| keys.contains_key(f.name.as_str())) {
            for field in &mut declaration.fields {
                if let Some(key) = keys.remove(field.name.as_str()) {
                    field.source_name = key;
                }
            }
        }
    }
}

fn parse_type_spec(
    node: Node<'_>,
    source_bytes: &[u8],
    diagnostics: &mut Vec<Diagnostic>,
) -> Declaration {
    let name = node
        .child_by_field_name("name")
        .map(|child_node| text_owned(child_node, source_bytes))
        .unwrap_or_default();
    let type_parameters = parse_type_parameters(node, source_bytes, diagnostics, Some(name.as_str()));
    let type_parameter_names = type_parameters
        .iter()
        .map(|type_parameter| type_parameter.name.clone())
        .collect::<BTreeSet<_>>();
    let type_node = node.child_by_field_name("type");
    let declaration_kind = type_node.map(|child_node| match child_node.kind() {
        "struct_type" => DeclarationKind::Struct,
        "interface_type" => DeclarationKind::Interface,
        _ => DeclarationKind::TypeAlias,
    }).unwrap_or(DeclarationKind::TypeAlias);

    let (fields, super_types, aliased_type) = match type_node {
        Some(type_node) if type_node.kind() == "struct_type" => parse_struct_members(
            type_node,
            source_bytes,
            &type_parameter_names,
            diagnostics,
            Some(name.as_str()),
        ),
        Some(type_node) if type_node.kind() == "interface_type" => (
            Vec::new(),
            parse_interface_embeds(
                type_node,
                source_bytes,
                &type_parameter_names,
                diagnostics,
                Some(name.as_str()),
            ),
            None,
        ),
        Some(type_node) => (
            Vec::new(),
            Vec::new(),
            Some(type_parser::parse_type_reference(
                SupportedLanguage::Go,
                type_node,
                source_bytes,
                &type_parameter_names,
                diagnostics,
                Some(name.as_str()),
            )),
        ),
        None => (Vec::new(), Vec::new(), None),
    };

    Declaration {
        name,
        kind: declaration_kind,
        span: span(node),
        annotations: Vec::new(),
        type_parameters,
        super_types,
        fields,
        enum_values: Vec::new(),
        aliased_type,
    }
}

fn parse_type_alias(
    node: Node<'_>,
    source_bytes: &[u8],
    diagnostics: &mut Vec<Diagnostic>,
) -> Declaration {
    let name = node
        .child_by_field_name("name")
        .map(|child_node| text_owned(child_node, source_bytes))
        .unwrap_or_default();
    let type_parameters = parse_type_parameters(node, source_bytes, diagnostics, Some(name.as_str()));
    let type_parameter_names = type_parameters
        .iter()
        .map(|type_parameter| type_parameter.name.clone())
        .collect::<BTreeSet<_>>();

    Declaration {
        name: name.clone(),
        kind: DeclarationKind::TypeAlias,
        span: span(node),
        annotations: Vec::new(),
        type_parameters,
        super_types: Vec::new(),
        fields: Vec::new(),
        enum_values: Vec::new(),
        aliased_type: node.child_by_field_name("type").map(|child_node| {
            type_parser::parse_type_reference(
                SupportedLanguage::Go,
                child_node,
                source_bytes,
                &type_parameter_names,
                diagnostics,
                Some(name.as_str()),
            )
        }),
    }
}

fn parse_type_parameters(
    node: Node<'_>,
    source_bytes: &[u8],
    diagnostics: &mut Vec<Diagnostic>,
    declaration_name: Option<&str>,
) -> Vec<TypeParameter> {
    let Some(type_parameters_node) = node.child_by_field_name("type_parameters") else {
        return Vec::new();
    };

    named_children_of_kind(type_parameters_node, "type_parameter_declaration")
        .into_iter()
        .map(|type_parameter_node| {
            let parameter_name = named_children(type_parameter_node)
                .into_iter()
                .find(|child_node| child_node.kind() == "identifier")
                .map(|child_node| text_owned(child_node, source_bytes))
                .unwrap_or_default();
            let constraints = type_parameter_node
                .child_by_field_name("type")
                .map(|child_node| {
                    vec![type_parser::parse_type_reference(
                        SupportedLanguage::Go,
                        child_node,
                        source_bytes,
                        &BTreeSet::new(),
                        diagnostics,
                        declaration_name,
                    )]
                })
                .unwrap_or_default();

            TypeParameter {
                name: parameter_name,
                constraints,
                span: span(type_parameter_node),
            }
        })
        .collect()
}

fn parse_struct_members(
    node: Node<'_>,
    source_bytes: &[u8],
    type_parameter_names: &BTreeSet<String>,
    diagnostics: &mut Vec<Diagnostic>,
    declaration_name: Option<&str>,
) -> (Vec<Field>, Vec<crate::ir::TypeReference>, Option<crate::ir::TypeReference>) {
    let mut fields = Vec::new();
    let mut super_types = Vec::new();
    let field_declaration_nodes = named_children(node)
        .into_iter()
        .find(|child_node| child_node.kind() == "field_declaration_list")
        .map(named_children)
        .unwrap_or_default();

    for field_declaration_node in field_declaration_nodes {
        if field_declaration_node.kind() != "field_declaration" {
            continue;
        }
        let annotations = type_parser::extract_go_tag_annotations(field_declaration_node, source_bytes);
        let Some(names) = type_parser::go_json_field_source_name(field_declaration_node, source_bytes, annotations) else {
            continue;
        };
        let type_reference = field_declaration_node
            .child_by_field_name("type")
            .map(|child_node| {
                type_parser::parse_type_reference(
                    SupportedLanguage::Go,
                    child_node,
                    source_bytes,
                    type_parameter_names,
                    diagnostics,
                    declaration_name,
                )
            })
            .unwrap_or_else(|| type_parser::unknown_type(field_declaration_node, source_bytes));
        if names.is_promoted() {
            super_types.push(type_reference);
        } else {
            fields.extend(names.into_fields(field_declaration_node, type_reference));
        }
    }

    (fields, super_types, None)
}

fn parse_interface_embeds(
    node: Node<'_>,
    source_bytes: &[u8],
    type_parameter_names: &BTreeSet<String>,
    diagnostics: &mut Vec<Diagnostic>,
    declaration_name: Option<&str>,
) -> Vec<crate::ir::TypeReference> {
    let mut super_types = Vec::new();

    for child_node in named_children(node) {
        match child_node.kind() {
            "type_elem" => super_types.push(type_parser::parse_type_reference(
                SupportedLanguage::Go,
                child_node,
                source_bytes,
                type_parameter_names,
                diagnostics,
                declaration_name,
            )),
            "method_elem" => diagnostics.push(Diagnostic::warning(
                "go.interface.method_ignored",
                "Go interface methods are not represented in the declaration IR.",
                Some(span(child_node)),
                declaration_name,
            )),
            _ => {}
        }
    }

    super_types
}

#[cfg(all(test, feature = "language-grammars"))]
mod tests {
    use crate::analyzer::analyze_source;
    use crate::language::SupportedLanguage;

    #[test]
    fn generated_codec_keys_override_lossy_struct_tags() {
        let analysis = analyze_source(SupportedLanguage::Go, r#"package p
            type Root struct { Empty int; Quote string; Comma int }
            func (value Root) MarshalJSON() ([]byte, error) {
                fields := make(map[string]any)
                fields[""] = value.Empty
                fields["a\"b"] = value.Quote
                if value.Comma != 0 { fields["a,b"] = value.Comma }
                return json.Marshal(fields)
            }
        "#).unwrap();
        let names: Vec<_> = analysis.declarations[0].fields.iter().map(|f| f.source_name.as_str()).collect();
        assert_eq!(names, ["", "a\"b", "a,b"]);
    }

    #[test]
    fn go_embedded_fields_honor_rename_and_skip_before_promotion() {
        let analysis = analyze_source(SupportedLanguage::Go, r#"package p
            type R struct {
                Base
                Ignored `json:"-"`
                *Details `json:"details,omitempty"`
                Inner struct {
                    Hidden `json:"-"`
                    Info `json:"info"`
                    private int
                    Price int `json:",string"`
                }
            }
        "#).unwrap();
        assert!(analysis.diagnostics.is_empty(), "{:?}", analysis.diagnostics);
        let root = serde_json::to_value(&analysis.declarations[0]).unwrap();
        assert_eq!(root["super_types"].as_array().unwrap().len(), 1);
        assert_eq!(root["super_types"][0]["name"], "Base");
        let fields = &root["fields"];
        assert_eq!(fields.as_array().unwrap().len(), 2);
        assert_eq!(fields[0]["name"], "Details");
        assert_eq!(fields[0]["source_name"], "details");
        assert_eq!(fields[0]["optional"], true);
        assert_eq!(fields[0]["type"]["wrapped_type"]["name"], "Details");
        let inner = &fields[1]["type"]["fields"];
        assert_eq!(inner.as_array().unwrap().len(), 2);
        assert_eq!(inner[0]["source_name"], "info");
        assert_eq!(inner[0]["type"]["name"], "Info");
        assert_eq!(inner[1]["type"]["primitive"], "string");
    }

    #[test]
    fn go_tags_preserve_spaces_escapes_options_and_default_naming() {
        let analysis = analyze_source(SupportedLanguage::Go, r#"package p
            type R struct {
                URL string
                hidden int `json:"visible"`
                Name string `xml:"a b" json:"full name"`
                Age *int `json:"n,omitempty,string"`
                Field string `json:"-,"`
                Ignored int `json:"-"`
                Label string "json:\"\\u0041\\x20B\""
                Items []int `json:",string"`
            }
        "#).unwrap();
        assert!(analysis.diagnostics.is_empty(), "{:?}", analysis.diagnostics);
        let fields = &analysis.declarations[0].fields;
        let names = fields.iter().map(|field| field.source_name.as_str()).collect::<Vec<_>>();
        assert_eq!(names, ["url", "full name", "n", "-", "A B", "items"]);
        assert_eq!(fields[1].annotations[1].text, r#"json:"full name""#);
        assert!(fields[2].optional);
        let fields = serde_json::to_value(fields).unwrap();
        assert_eq!(fields[2]["type"]["wrapped_type"]["primitive"], "string");
        assert_eq!(fields[5]["type"]["kind"], "list");
    }

    #[test]
    fn go_byte_slices_and_runes_use_wire_types_and_fixed_arrays_warn() {
        let analysis = analyze_source(
            SupportedLanguage::Go,
            "package p\ntype R struct { Data []byte; Bytes []uint8; Ch rune; Fixed [3]byte }\n",
        ).unwrap();
        assert_eq!(analysis.diagnostics.len(), 1);
        assert_eq!(analysis.diagnostics[0].code, "go.array.length_ignored");
        let fields = serde_json::to_value(&analysis.declarations[0].fields).unwrap();
        assert_eq!(fields[0]["type"]["primitive"], "string");
        assert_eq!(fields[1]["type"]["primitive"], "string");
        assert_eq!(fields[2]["type"]["primitive"], "integer");
        assert_eq!(fields[3]["type"]["element_type"]["primitive"], "integer");
    }
}
