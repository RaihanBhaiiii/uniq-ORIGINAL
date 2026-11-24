use adblock::{
    lists::{FilterSet, ParseOptions},
    request::Request,
    resources::Resource,
    Engine,
};
use jni::{
    objects::{JObject, JString},
    sys::{jboolean, jstring, JNI_FALSE, JNI_TRUE},
    JNIEnv,
};
use std::sync::{Mutex, OnceLock};

static ENGINE: OnceLock<Mutex<Option<Engine>>> = OnceLock::new();

fn engine_store() -> &'static Mutex<Option<Engine>> {
    ENGINE.get_or_init(|| Mutex::new(None))
}

fn java_string(env: &mut JNIEnv<'_>, value: JString<'_>) -> Option<String> {
    env.get_string(&value).ok().map(Into::into)
}

#[no_mangle]
pub extern "system" fn Java_com_uniqbrowser_NativeAdBlocker_nativeInit(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    rules: JString<'_>,
    resource_json: JString<'_>,
) -> jboolean {
    let (Some(rules), Some(resource_json)) = (
        java_string(&mut env, rules),
        java_string(&mut env, resource_json),
    ) else {
        return JNI_FALSE;
    };
    if rules.trim().is_empty() {
        return JNI_FALSE;
    }

    // Build away from the lock so existing pages keep using the previous engine during updates.
    let mut filters = FilterSet::new(false);
    filters.add_filter_list(rules, ParseOptions::default());
    let mut engine = Engine::new_with_filter_set(filters);
    if let Ok(resources) = serde_json::from_str::<Vec<Resource>>(&resource_json) {
        engine.use_resources(resources);
    }
    match engine_store().lock() {
        Ok(mut current) => {
            *current = Some(engine);
            JNI_TRUE
        }
        Err(_) => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_uniqbrowser_NativeAdBlocker_nativeShouldBlock(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    url: JString<'_>,
    source_url: JString<'_>,
    request_type: JString<'_>,
    method: JString<'_>,
) -> jboolean {
    let (Some(url), Some(source_url), Some(request_type), Some(method)) = (
        java_string(&mut env, url),
        java_string(&mut env, source_url),
        java_string(&mut env, request_type),
        java_string(&mut env, method),
    ) else {
        return JNI_FALSE;
    };
    let Ok(request) = Request::new(&url, &source_url, &request_type, &method) else {
        return JNI_FALSE;
    };

    // This is called for every subresource the extension sees, so it must never fail closed:
    // a missing or rebuilding engine has to let the request through instead of blanking pages.
    match engine_store().lock() {
        Ok(current) => match current.as_ref() {
            Some(engine) if engine.check_network_request(&request).should_block() => JNI_TRUE,
            _ => JNI_FALSE,
        },
        Err(_) => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_uniqbrowser_NativeAdBlocker_nativeIsReady(
    _env: JNIEnv<'_>,
    _this: JObject<'_>,
) -> jboolean {
    match engine_store().lock() {
        Ok(current) if current.is_some() => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_uniqbrowser_NativeAdBlocker_nativeCosmeticCss(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    url: JString<'_>,
) -> jstring {
    let Some(url) = java_string(&mut env, url) else {
        return std::ptr::null_mut();
    };
    let css = match engine_store().lock() {
        Ok(current) => current
            .as_ref()
            .map(|engine| {
                let mut selectors: Vec<String> = engine
                    .url_cosmetic_resources(&url)
                    .hide_selectors
                    .into_iter()
                    .collect();
                selectors.sort_unstable();
                selectors
                    .into_iter()
                    .map(|selector| format!("{selector} {{ display: none !important; }}"))
                    .collect::<Vec<_>>()
                    .join("\n")
            })
            .unwrap_or_default(),
        Err(_) => String::new(),
    };
    env.new_string(css)
        .map(|value| value.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_uniqbrowser_NativeAdBlocker_nativeScriptlets(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    url: JString<'_>,
) -> jstring {
    let Some(url) = java_string(&mut env, url) else {
        return std::ptr::null_mut();
    };
    let script = match engine_store().lock() {
        Ok(current) => current
            .as_ref()
            .map(|engine| engine.url_cosmetic_resources(&url).injected_script)
            .unwrap_or_default(),
        Err(_) => String::new(),
    };
    env.new_string(script)
        .map(|value| value.into_raw())
        .unwrap_or(std::ptr::null_mut())
}
