"""Provider-neutral local GGUF LLM adapter for the Phonebooth core.

This module is core/reusable: it carries NO deployment or model-specific
configuration. The caller supplies model path and generation settings from
the consuming application.

FAIL-LOUD CONTRACT (real tier): a missing/unloadable model raises. There is
NO scripted reply, echo, or canned fallback anywhere in this adapter.
"""
