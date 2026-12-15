# Source provenance

Native Android control contracts, adapters, mutation ledger and selected dispatch/schema logic are selectively reused from [ru-aish/pocket-mcp](https://github.com/ru-aish/pocket-mcp), commit `777add9fdf6193dd94ec9541d0278405dc0761f5`, at the repository owner's request. The upstream repository did not declare a license at extraction. Its transport, tunnel libraries, signing material and credentials are excluded. Reused source remains subject to its owner's rights; no new license grant over that material is inferred.

The Pi, Pi9, and `@earendil-works/pi-mcp` source/dependency pins are recorded in `runtime/SOURCE_PINS.json`. Pi MCP is MIT-licensed; its embedded Model Context Protocol TypeScript SDK adaptation carries the additional MIT notice in `app/src/main/assets/runtime-notices.txt`. Javet 6.0.2 is Apache-2.0; its Android AAR embeds Node and V8 with their upstream notices. Gradle wrapper files originate with Gradle (Apache-2.0). AndroidX test libraries are build/test-only (Apache-2.0).

## Spring Phase 115 private evaluation

The Java inference engine reads the frozen JCH1 format. The separately provisioned evaluation pack contains a [Google speech embedding](https://www.kaggle.com/models/google/speech-embedding/TensorFlow1/speech-embedding/1) derived from [Drew Bednar's conversion](https://huggingface.co/androiddrew/google-speech-embedding-pytorch/tree/ad7a3dd93b02f83797a040857425d6343d98680a). See its [Apache 2.0 license](docs/rs1/LICENSE) and [notice](docs/rs1/NOTICE). The upstream terms do not clear the assembled detector for redistribution. No Spring weights, training inputs, or training code are included; do not bundle or upload the evaluation pack. The existing shipped openWakeWord assets retain their own notices.
