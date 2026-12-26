use std::collections::{BTreeMap, BTreeSet};
use tree_sitter::Node;
use crate::diagnostics::Diagnostic;
use crate::ir::{Annotation, Declaration, DeclarationKind, EnumValue, Field, TypeParameter, TypeReference};
use crate::source::{has_token, named_children, span, text, text_owned};
use crate::type_parser::csharp::{parse, with_arity};

pub(crate) fn analyze(root: Node<'_>, source: &[u8], diagnostics: &mut Vec<Diagnostic>) -> Vec<Declaration> {
    let mut out = vec![];
    visit(root, "", None, source, diagnostics, &mut out, &mut BTreeMap::new());
    let known = declaration_names(&out);
    for declaration in &mut out {
        for field in &mut declaration.fields { resolve_names(&mut field.type_reference, &declaration.name, &known, diagnostics); }
        if let Some(alias) = &mut declaration.aliased_type { resolve_names(alias, &declaration.name, &known, diagnostics); }
        declaration.name = known[&declaration.name].clone();
    }
    for diagnostic in diagnostics {
        if let Some(name) = &mut diagnostic.declaration_name {
            if let Some(resolved) = known.get(name) { *name = resolved.clone(); }
        }
    }
    out
}

// Resolve using CLR-style names, but expose arity only where the IR would otherwise collide.
fn declaration_names(declarations: &[Declaration]) -> BTreeMap<String, String> {
    fn base_name(d: &Declaration) -> &str {
        if d.type_parameters.is_empty() { return &d.name; }
        d.name.rsplit_once('`').map_or(d.name.as_str(), |(base, _)| base)
    }
    let mut arities = BTreeMap::<&str, BTreeSet<usize>>::new();
    for d in declarations {
        arities.entry(base_name(d)).or_default().insert(d.type_parameters.len());
    }
    let mut names = BTreeMap::<String, String>::new();
    for d in declarations {
        let base = base_name(d);
        let name = if arities[base].len() > 1 { d.name.as_str() } else { base };
        let resolved = match name.rsplit_once('.') {
            Some((parent, local)) if names.contains_key(parent) => qualify(&names[parent], local),
            _ => name.to_owned(),
        };
        names.insert(d.name.clone(), resolved);
    }
    names
}

fn empty(node: Node<'_>, name: String, kind: DeclarationKind) -> Declaration {
    Declaration { name, kind, span: span(node), annotations: vec![], type_parameters: vec![], super_types: vec![], fields: vec![], enum_values: vec![], aliased_type: None }
}
fn qualify(prefix: &str, name: &str) -> String { if prefix.is_empty() { name.into() } else { format!("{prefix}.{name}") } }
fn clean(name: &str) -> String { name.trim_start_matches('@').to_owned() }
fn warning(code: &str, message: impl Into<String>, node: Node<'_>, owner: Option<&str>, diagnostics: &mut Vec<Diagnostic>) {
    diagnostics.push(Diagnostic::warning(code, message, Some(span(node)), owner));
}

// A nested type in Outer<T> has a different owner from the same name in Outer.
type PartialTypes = BTreeMap<(Option<usize>, String, &'static str), usize>;

fn visit(node: Node<'_>, prefix: &str, enclosing: Option<usize>, source: &[u8], diagnostics: &mut Vec<Diagnostic>, out: &mut Vec<Declaration>, partials: &mut PartialTypes) {
    match node.kind() {
        "compilation_unit" | "declaration_list" => {
            let mut scope = prefix.to_owned();
            for child in named_children(node) {
                if child.kind() == "file_scoped_namespace_declaration" {
                    if let Some(name) = child.child_by_field_name("name") { scope = qualify(prefix, text(name, source)); }
                } else { visit(child, &scope, enclosing, source, diagnostics, out, partials); }
            }
        }
        "namespace_declaration" => {
            if let (Some(name), Some(body)) = (node.child_by_field_name("name"), node.child_by_field_name("body")) {
                visit(body, &qualify(prefix, text(name, source)), enclosing, source, diagnostics, out, partials);
            }
        }
        "class_declaration" | "struct_declaration" | "record_declaration" | "enum_declaration" => {
            let Some(name_node) = node.child_by_field_name("name") else { return; };
            let children = named_children(node);
            let parameters = children.iter().find(|n| n.kind() == "type_parameter_list")
                .map(|list| named_children(*list).into_iter().filter(|p| p.kind() == "type_parameter")
                    .filter_map(|p| p.child_by_field_name("name"))
                    .map(|p| TypeParameter { name: clean(text(p, source)), constraints: vec![], span: span(p) })
                    .collect::<Vec<_>>()).unwrap_or_default();
            let name = qualify(prefix, &with_arity(&clean(text(name_node, source)), parameters.len()));
            let declaration = parse_record(node, name.clone(), parameters, source, diagnostics);
            let index = if node.kind() != "enum_declaration" && children.iter().any(|n| n.kind() == "modifier" && text(*n, source) == "partial") {
                let kind = if node.kind() == "record_declaration" && has_token(node, "struct") { "record_struct" } else { node.kind() };
                *partials.entry((enclosing, name.clone(), kind)).or_insert(out.len())
            } else { out.len() };
            if let Some(previous) = out.get_mut(index) {
                previous.fields.extend(declaration.fields);
            } else {
                out.push(declaration);
            }
            if let Some(body) = node.child_by_field_name("body") {
                for child in named_children(body).into_iter().filter(|c| matches!(c.kind(), "class_declaration" | "struct_declaration" | "record_declaration" | "enum_declaration")) {
                    visit(child, &name, Some(index), source, diagnostics, out, partials);
                }
            }
        }
        "using_directive" => {
            if let Some(name_node) = node.child_by_field_name("name") {
                if let Some(ty) = named_children(node).into_iter().find(|c| c.id() != name_node.id()) {
                    let name = qualify(prefix, text(name_node, source));
                    let mut declaration = empty(node, name.clone(), DeclarationKind::TypeAlias);
                    declaration.aliased_type = Some(parse(ty, source, &BTreeSet::new(), diagnostics, Some(&name)));
                    out.push(declaration);
                }
            }
        }
        kind if kind.starts_with("preproc_if") => warning("csharp.conditional.unsupported", "Conditional declarations are not selected or evaluated.", node, None, diagnostics),
        _ => {}
    }
}

fn parse_record(node: Node<'_>, name: String, parameters: Vec<TypeParameter>, source: &[u8], diagnostics: &mut Vec<Diagnostic>) -> Declaration {
    let kind = match node.kind() { "struct_declaration" => DeclarationKind::Struct, "record_declaration" => DeclarationKind::Record, "enum_declaration" => DeclarationKind::Enum, _ => DeclarationKind::Class };
    let mut declaration = empty(node, name.clone(), kind);
    if named_children(node).iter().any(|n| n.kind() == "base_list") { warning("csharp.base.unsupported", "External/base type members are not merged without a resolved declaration mapping.", node, Some(&name), diagnostics); }
    let type_names = parameters.iter().map(|p| p.name.clone()).collect::<BTreeSet<_>>();
    declaration.type_parameters = parameters;
    if node.kind() == "record_declaration" {
        if let Some(parameters) = named_children(node).into_iter().find(|n| n.kind() == "parameter_list") {
            for parameter in named_children(parameters).into_iter().filter(|n| n.kind() == "parameter") {
                if let (Some(key), Some(ty)) = (parameter.child_by_field_name("name"), parameter.child_by_field_name("type")) {
                    declaration.fields.push(parse_field(parameter, key, ty, true, source, diagnostics, &name, &type_names));
                }
            }
        }
    }
    if let Some(body) = node.child_by_field_name("body") {
        for member in named_children(body) {
            if member.kind() == "enum_member_declaration" {
                if let Some(key) = member.child_by_field_name("name") {
                    declaration.enum_values.push(EnumValue { name: clean(text(key, source)), value_text: member.child_by_field_name("value").map(|v| text_owned(v, source)), span: span(member) });
                }
                continue;
            }
            if member.kind().starts_with("preproc_if") { warning("csharp.conditional.unsupported", "Conditional members are not evaluated.", member, Some(&name), diagnostics); continue; }
            if !matches!(member.kind(), "field_declaration" | "property_declaration") { continue; }
            let modifiers = named_children(member).into_iter().filter(|n| n.kind() == "modifier").map(|n| text(n, source)).collect::<Vec<_>>();
            if !modifiers.contains(&"public") || modifiers.contains(&"static") || modifiers.contains(&"const") { continue; }
            if member.kind() == "property_declaration" {
                if let (Some(key), Some(ty)) = (member.child_by_field_name("name"), member.child_by_field_name("type")) {
                    declaration.fields.push(parse_field(member, key, ty, false, source, diagnostics, &name, &type_names));
                }
            } else if let Some(variables) = named_children(member).into_iter().find(|n| n.kind() == "variable_declaration") {
                if let Some(ty) = variables.child_by_field_name("type") {
                    for variable in named_children(variables).into_iter().filter(|n| n.kind() == "variable_declarator") {
                        if let Some(key) = variable.child_by_field_name("name") { declaration.fields.push(parse_field(member, key, ty, false, source, diagnostics, &name, &type_names)); }
                    }
                }
            }
        }
    }
    declaration
}

fn parse_field(node: Node<'_>, key: Node<'_>, ty: Node<'_>, is_record_parameter: bool, source: &[u8], diagnostics: &mut Vec<Diagnostic>, owner: &str, type_names: &BTreeSet<String>) -> Field {
    let name = clean(text(key, source));
    let mut source_name = name.clone();
    let mut annotations = vec![];
    for list in named_children(node).into_iter().filter(|n| n.kind() == "attribute_list") {
        let target = named_children(list).into_iter().find(|n| n.kind() == "attribute_target_specifier").map(|n| text(n, source).trim_end_matches(':').trim());
        for attribute in named_children(list).into_iter().filter(|n| n.kind() == "attribute") {
            let attribute_name = attribute.child_by_field_name("name").map(|n| text(n, source)).unwrap_or("");
            annotations.push(Annotation { name: attribute_name.to_owned(), text: text_owned(attribute, source), span: span(attribute) });
            if matches!(attribute_name.strip_prefix("global::").unwrap_or(attribute_name), "JsonPropertyName" | "JsonPropertyNameAttribute" | "System.Text.Json.Serialization.JsonPropertyName" | "System.Text.Json.Serialization.JsonPropertyNameAttribute") {
                if is_record_parameter && target != Some("property") || target.is_some_and(|t| !matches!(t, "property" | "field")) {
                    warning("csharp.attribute.target", "JsonPropertyName must target the generated record property, not its constructor parameter.", attribute, Some(owner), diagnostics); continue;
                }
                let args = named_children(attribute).into_iter().find(|n| n.kind() == "attribute_argument_list").map(named_children).unwrap_or_default();
                let literal = if args.len() == 1 && args[0].child_by_field_name("name").is_none() { named_children(args[0]).into_iter().next() } else { None };
                let decoded = literal.and_then(|literal| decode_string(text(literal, source)));
                if let Some(value) = decoded { source_name = value; }
                else { warning("csharp.attribute.value", "JsonPropertyName requires a supported literal string; attribute expressions are not evaluated.", attribute, Some(owner), diagnostics); }
            } else {
                warning("csharp.attribute.unsupported", format!("Attribute `{attribute_name}` is retained but its serialization behavior is not evaluated."), attribute, Some(owner), diagnostics);
            }
        }
    }
    let optional = is_record_parameter && has_token(node, "=") || node.prev_named_sibling().is_some_and(|n| n.kind() == "comment" && text(n, source).trim() == "// JSONinja optional v1");
    Field { name, source_name, optional, span: span(node), annotations, type_reference: parse(ty, source, type_names, diagnostics, Some(owner)) }
}

fn decode_string(raw: &str) -> Option<String> {
    if let Some(verbatim) = raw.strip_prefix("@\"") { return Some(verbatim.strip_suffix('"')?.replace("\"\"", "\"")); }
    if raw.starts_with('"') { return serde_json::from_str::<String>(raw).ok(); }
    None
}

fn resolve_names(reference: &mut TypeReference, owner: &str, known: &BTreeMap<String, String>, diagnostics: &mut Vec<Diagnostic>) {
    match reference {
        TypeReference::Named { name, span, type_arguments, is_type_parameter: false } => {
            for arg in type_arguments.iter_mut() { resolve_names(arg, owner, known, diagnostics); }
            let mut prefix = owner;
            loop {
                let scoped = qualify(prefix, name);
                if let Some(resolved) = known.get(&scoped) { *name = resolved.clone(); return; }
                if prefix.is_empty() { break; }
                prefix = prefix.rsplit_once('.').map(|(parent, _)| parent).unwrap_or("");
            }
            let code = if type_arguments.is_empty() { "csharp.type.unresolved" } else { "csharp.generic.unsupported" };
            diagnostics.push(Diagnostic::warning(code, format!("C# type `{name}` is not declared in this source."), Some(span.clone()), Some(owner)));
            if !type_arguments.is_empty() {
                *reference = TypeReference::Unknown { raw_text: name.clone(), span: span.clone() };
            }
        }
        TypeReference::List { element_type, .. } => resolve_names(element_type, owner, known, diagnostics),
        TypeReference::Nullable { wrapped_type, .. } => resolve_names(wrapped_type, owner, known, diagnostics),
        TypeReference::Map { key_type, value_type, .. } => { resolve_names(key_type, owner, known, diagnostics); resolve_names(value_type, owner, known, diagnostics); }
        _ => {}
    }
}

#[cfg(all(test, feature = "language-grammars"))]
#[test]
fn csharp_only_merges_explicit_partial_types_in_the_same_scope() {
    use crate::analyzer::analyze_source;
    use crate::ir::PrimitiveKind;
    use crate::language::SupportedLanguage;

    let source = r#"namespace A { partial class Root { public int Id; } }
        namespace B { partial class Root { public bool Other; } }
        namespace A { partial class Root {
            [global::System.Text.Json.Serialization.JsonPropertyName(@"display-name")]
            public global::System.String Name { get; set; }
        } }"#;
    let result = analyze_source(SupportedLanguage::CSharp, source).unwrap();
    assert!(result.diagnostics.is_empty(), "{result:?}");
    assert_eq!(result.declarations.len(), 2);
    let first = &result.declarations[0];
    assert_eq!(first.name, "A.Root");
    assert_eq!(first.fields.len(), 2);
    assert_eq!(first.fields[0].name, "Id");
    assert_eq!(first.fields[1].source_name, "display-name");
    assert!(matches!(first.fields[1].type_reference, TypeReference::Primitive { primitive: PrimitiveKind::String, .. }));
    assert_eq!(result.declarations[1].fields[0].name, "Other");

    let separate = analyze_source(SupportedLanguage::CSharp, "partial class A {} class A {} partial class A<T> {}").unwrap();
    assert_eq!(separate.declarations.len(), 3);
}

#[cfg(all(test, feature = "language-grammars"))]
#[test]
fn csharp_overloads_keep_declarations_and_references_distinct_by_arity() {
    use crate::analyzer::analyze_source;
    use crate::language::SupportedLanguage;

    let result = analyze_source(SupportedLanguage::CSharp, r#"namespace N {
        class Root { public A Plain; public A<int> One; public N.A<int, bool> Two; public A<int>.Inner Child; public Box<A> Boxed; }
        partial class A<T> { public T Value; public class Inner {} }
        class A { public class Inner {} }
        partial class A<T> { public int Id; }
        class A<T, U> {}
        class Box<T> {}
    }"#).unwrap();
    assert!(result.diagnostics.is_empty(), "{result:?}");
    let declarations = &result.declarations;
    let names = declarations.iter().map(|d| d.name.as_str()).collect::<Vec<_>>();
    assert_eq!(names, ["N.Root", "N.A`1", "N.A`1.Inner", "N.A", "N.A.Inner", "N.A`2", "N.Box"]);
    let fields = &declarations[0].fields;
    assert_eq!(fields.len(), 5);
    for (field, index) in fields.iter().zip([3, 1, 5, 2, 6]) {
        assert!(matches!(&field.type_reference, TypeReference::Named { name, .. } if name == names[index]));
    }
    assert_eq!(declarations[1].fields.len(), 2);
    assert_eq!(declarations[1].type_parameters[0].name, "T");
    assert!(matches!(declarations[1].fields[0].type_reference, TypeReference::Named { is_type_parameter: true, .. }));
    assert!(matches!(&fields[4].type_reference, TypeReference::Named { type_arguments, .. }
        if matches!(&type_arguments[0], TypeReference::Named { name, .. } if name == "N.A")));
}
