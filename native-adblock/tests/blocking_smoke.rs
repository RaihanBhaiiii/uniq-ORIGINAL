use adblock::{
    lists::{FilterSet, ParseOptions},
    request::Request,
    resources::Resource,
    Engine,
};

const BRAVE_FILTERS: &str = include_str!("../../app/src/main/assets/filters.txt");
const BRAVE_RESOURCES: &str = include_str!("../../app/src/main/assets/brave-resources.json");

fn bundled_engine() -> Engine {
    let mut filter_set = FilterSet::new(false);
    filter_set.add_filter_list(BRAVE_FILTERS.to_owned(), ParseOptions::default());
    let mut engine = Engine::new_with_filter_set(filter_set);
    let resources: Vec<Resource> = serde_json::from_str(BRAVE_RESOURCES)
        .expect("bundled Brave resource list must be valid JSON");
    engine.use_resources(resources);
    engine
}

#[test]
fn bundled_brave_rules_block_a_known_ad_request() {
    let engine = bundled_engine();
    let request = Request::new(
        "https://doubleclick.net/ad.js",
        "https://www.spiegel.de/",
        "script",
        "GET",
    )
    .expect("test request should parse");
    assert!(
        engine.check_network_request(&request).should_block(),
        "Brave's bundled filter snapshot should block this known ad request"
    );
}

#[test]
fn bundled_brave_assets_are_present_and_substantial() {
    assert!(BRAVE_FILTERS.lines().count() > 50_000);
    assert!(BRAVE_FILTERS.contains("doubleclick.net"));
    assert!(BRAVE_RESOURCES.starts_with("["));
}
