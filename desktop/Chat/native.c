// A single main-process binding. AppKit callbacks may arrive outside a JS
// handle scope, so enqueue a copy on Node's loop instead of re-entering V8.
#include <node_api.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>

extern void okou_dispatch(const char *, const char *, void (*)(const char *));
static napi_threadsafe_function events;

static void deliver(napi_env env, napi_value callback, void *context, void *data) {
  napi_value receiver, payload;
  if (env && napi_get_undefined(env, &receiver) == napi_ok &&
      napi_create_string_utf8(env, data, NAPI_AUTO_LENGTH, &payload) == napi_ok) {
    napi_call_function(env, receiver, callback, 1, &payload, NULL);
  }
  free(data);
}

static void publish(const char *message) {
  if (!events) return;
  char *copy = strdup(message);
  if (copy && napi_call_threadsafe_function(events, copy, napi_tsfn_nonblocking) != napi_ok)
    free(copy);
}

static void disconnect(void *context) {
  napi_release_threadsafe_function(events, napi_tsfn_abort);
  events = NULL;
}

static napi_value dispatch(napi_env env, napi_callback_info info) {
  napi_value args[2], result;
  char command[32], value[8192];
  size_t count = 2, length;
  if (!pthread_main_np() || !events ||
      napi_get_cb_info(env, info, &count, args, NULL, NULL) != napi_ok || count != 2 ||
      napi_get_value_string_utf8(env, args[0], command, sizeof(command), &length) != napi_ok ||
      length == sizeof(command) - 1 ||
      napi_get_value_string_utf8(env, args[1], value, sizeof(value), &length) != napi_ok ||
      length == sizeof(value) - 1 || length != strlen(value)) {
    napi_throw_type_error(env, NULL, "Invalid desktop command");
    return NULL;
  }
  okou_dispatch(command, value, publish);
  napi_get_undefined(env, &result);
  return result;
}

static napi_value connect_desktop(napi_env env, napi_callback_info info) {
  napi_value callback, name, send;
  size_t count = 1;
  if (!pthread_main_np() || events ||
      napi_get_cb_info(env, info, &count, &callback, NULL, NULL) != napi_ok || count != 1 ||
      napi_create_string_utf8(env, "OkouNative", NAPI_AUTO_LENGTH, &name) != napi_ok ||
      napi_create_function(env, "dispatch", NAPI_AUTO_LENGTH, dispatch, NULL, &send) != napi_ok ||
      napi_create_threadsafe_function(env, callback, NULL, name, 0, 1, NULL, NULL,
                                      NULL, deliver, &events) != napi_ok ||
      napi_add_env_cleanup_hook(env, disconnect, NULL) != napi_ok) {
    napi_throw_error(env, NULL, "Cannot connect to OkouNative");
    return NULL;
  }
  napi_unref_threadsafe_function(env, events);
  return send;
}

NAPI_MODULE_INIT() {
  napi_value connect;
  if (napi_create_function(env, "connect", NAPI_AUTO_LENGTH, connect_desktop, NULL, &connect) != napi_ok)
    return NULL;
  return connect;
}
