// Fixed Android bridge outputs, also consumed by the Android rendering tests.
use klipp_bridge::Bridge;
use serde_json::{Value, json};
use std::fs;

fn execute(b: &mut Bridge, command: &str, path: &std::path::Path) -> Value {
    let reply: Value = serde_json::from_str(&b.execute(command, &json!({"path":path}).to_string())).unwrap();
    assert_eq!(reply["ok"], true, "{reply}");
    reply["result"].clone()
}

#[test]
fn alpha17_project_round_trip() {
    let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/test/resources/projects/alpha17");
    let dir = std::env::temp_dir().join(format!("klipp-format-{}-{}", std::process::id(),
        std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()));
    fs::create_dir(&dir).unwrap();
    for name in ["wide", "tall"] {
        let expected: Value = serde_json::from_slice(&fs::read(root.join(format!("{name}.json"))).unwrap()).unwrap();
        let data = fs::read(root.join(format!("{name}.fcproj"))).unwrap();
        let path = dir.join(format!("{name}.fcproj"));
        // Marker-free: the only change in v17 was marker URLs. Simulate an earlier writer.
        for schema in [17, 16] {
            let mut project: Value = serde_json::from_slice(&data).unwrap();
            project["schema_version"] = json!(schema);
            let input = if schema == 17 { data.clone() } else { serde_json::to_vec(&project).unwrap() };
            fs::write(&path, &input).unwrap();
            let mut b = Bridge::new();
            let loaded = execute(&mut b, "file.open", &path);
            assert_eq!(loaded["schemaVersion"], schema);
            assert_eq!(fs::read(&path).unwrap(), input);
            let saved = execute(&mut b, "file.save", &path);
            let mut paths = vec![path.clone()];
            if schema == 16 || loaded["migrated"] == true {
                assert_eq!(loaded["migrated"], true);
                let backup = std::path::PathBuf::from(saved["backup"].as_str().unwrap());
                assert_eq!(fs::read(&backup).unwrap(), input);
                paths.push(backup);
            }
            for file in paths {
                let mut reopened = Bridge::new();
                execute(&mut reopened, "file.open", &file);
                for bridge in [&b, &reopened] {
                    let actual: Value = serde_json::from_str(&bridge.snapshot()).unwrap();
                    for key in ["fps", "sequence"] {
                        assert_eq!(actual[key], expected[key], "{name} schema {schema} {key}");
                    }
                }
            }
        }
        let mut future: Value = serde_json::from_slice(&data).unwrap();
        future["schema_version"] = json!(99999);
        let bytes = serde_json::to_vec(&future).unwrap();
        fs::write(&path, &bytes).unwrap();
        let reply: Value = serde_json::from_str(&Bridge::new().execute("file.open", &json!({"path":path}).to_string())).unwrap();
        assert_eq!(reply["ok"], false);
        assert_eq!(fs::read(&path).unwrap(), bytes);
    }
    fs::remove_dir_all(dir).unwrap();
}
