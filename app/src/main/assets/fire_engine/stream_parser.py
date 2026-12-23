"""Provider streaming tool-call fragment merging (pure)."""
import json


def _merge_tool_call(tool_calls, tc, index_hint=0):
    """Merge one streamed tool-call fragment into the slot table.

    Providers disagree on shape: delta.tool_calls fragments, a whole
    message.tool_calls in the final chunk, legacy function_call, and
    arguments as a dict instead of a JSON string all occur in the
    wild. Dropping any of them looks exactly like "the agent never
    runs commands" on the phone, so every shape lands here."""
    if not isinstance(tc, dict):
        return
    fn = tc.get("function") if isinstance(tc.get("function"), dict) else tc
    index = tc.get("index", index_hint)
    if not isinstance(index, int):
        index = index_hint
    slot = tool_calls.setdefault(index, {"id": "", "name": "",
                                         "arguments": ""})
    if tc.get("id"):
        slot["id"] = str(tc["id"])
    name = fn.get("name") or ""
    if name:
        # A whole-message call repeats the full name; fragments append.
        if slot["name"] and name.startswith(slot["name"]):
            slot["name"] = name
        elif name not in slot["name"]:
            slot["name"] += name
    arguments = fn.get("arguments")
    if arguments is None:
        arguments = fn.get("parameters")
    if isinstance(arguments, (dict, list)):
        slot["arguments"] = json.dumps(arguments, ensure_ascii=False)
    elif arguments:
        text = str(arguments)
        if slot["arguments"] and text.startswith(slot["arguments"]):
            slot["arguments"] = text
        else:
            slot["arguments"] += text
