# OCR for Labels developer glossary

One name per concept in new code, comments and docs. The project-wide rules are in
`agents/extension-team/shared/NAMING_AND_CONCEPTS.md` (QPSC monorepo); this file adds the terms
specific to this extension and lists the names that must not change. Everything below was read
from the code; when the code changes, change this file in the same commit.

## Terms

| Concept | Use | Where |
|---|---|---|
| Label image | the photograph of the slide label stored in the image file as an associated image; never the tissue image | `utilities/LabelImageUtility`, `utilities/ProjectLabelImages` |
| Label extraction | cropping and flipping an associated image to get the label out of it | `model/LabelExtractionConfig`, `ui/LabelExtractionDialog` |
| Text block | one piece of recognized text with its bounding box and confidence | `model/TextBlock`, `model/BoundingBox` |
| Field | a text block in reading order; a field index is its position in a result | `OCR4Labels.setMetadata(int, String)` |
| Region type | what a region holds: `TEXT`, `BARCODE` or `AUTO` (try barcode, then text) | `model/RegionType`, `service/UnifiedDecoderService` |
| Page segmentation mode | how Tesseract splits the label into lines and words | `OCRConfiguration.PageSegMode`, `ui/PSMOption` |
| Literal text | transcribe the characters as seen, with no dictionary correction (the default) | `OCRConfiguration`, `OCRBuilder.literal` |
| Template | saved field-to-metadata-key mappings, with the OCR configuration and label extraction, applied to many images | `model/OCRTemplate` |
| Vocabulary | a list of expected values that recognized text is matched and corrected against | `utilities/TextMatcher` |
| Text filter | a named regular-expression cleanup applied to recognized text | `utilities/TextFilters` |
| Metadata key | the project-entry metadata key a field is written to; checked before use | `utilities/MetadataKeyValidator`, `utilities/OCRMetadataManager` |
| Result generation | the counter that drops a scan result when the selected image changed while it ran | `ui/ResultGeneration` |

## Look-alikes that stay separate

| Pair | Difference |
|---|---|
| `OCR4Labels` / `OCRController` | static scripting entry points for the current image / the singleton that owns the engines and that the README shows scripts calling |
| `OCRConfiguration` / `OCRPreferences` | the settings of one OCR call / the user's saved defaults |
| engine (`OCREngine`, `BarcodeEngine`) / decoder (`UnifiedDecoderService`) | one recognizer each / the choice between them by region type |

## Never change

Contracts with saved preferences, template files on users' disks, metadata already in users'
projects, and users' scripts. Add to them; do not rename or remove.

- **Preference keys** in `preferences/OCRPreferences` with the prefix `ocr4labels.`:
  `language`, `tessdataPath`, `minConfidence`, `autoRotate`, `enhanceContrast`,
  `detectOrientation`, `pageSegMode`, `metadataPrefix`, `labelImageKeywords`,
  `autoRunOnEntrySwitch`, `literalText`, `dialogWidth`, `dialogHeight`,
  `pageSegModeDefaultVersion`. The stored `pageSegMode` value is the integer of a `PageSegMode`
  constant (`getValue()`), so those integers are part of the contract.
- **Default metadata key prefix** `OCR_` (`OCRPreferences.DEFAULT_METADATA_PREFIX`): metadata
  written with it is already in users' projects.
- **Template JSON** (`OCRTemplate`, default file name `ocr_template.json`), as Gson writes it:
  `name`, `description`, `fieldMappings`, `configuration`, `labelExtraction`,
  `createdTimestamp`, `useFixedPositions`; per mapping `fieldIndex`, `metadataKey`,
  `exampleText`, `enabled`, `normalizedX`, `normalizedY`, `normalizedWidth`,
  `normalizedHeight`, `hasBoundingBox`; in `labelExtraction` `sourceImageName`, `cropX`,
  `cropY`, `cropWidth`, `cropHeight`, `flipHorizontal`, `flipVertical`; and the field names of
  `OCRConfiguration`, including its enum constant names.
- **Scripting API**: every public static method of `OCR4Labels` (`runOCR`, `runOCRDetailed`,
  `builder`, `setMetadataValue`, `setMetadata`, `setMetadataFromMap`, `hasLabelImage`,
  `getLabelImage`, `invertImage`, `getAssociatedImageNames`, `getCurrentImageName`, `cleanup`);
  every public method of `OCRBuilder`, whose `toScript()` output users paste into scripts; and
  what the README's script reference shows: `OCRController.getInstance()`, `performOCR`,
  `performOCRAsync`, `decodeBarcode`, `decodeBarcodeAsync`, `decodeRegion`,
  `decodeRegionAsync`, `OCRConfiguration.builder()` and its methods,
  `LabelImageUtility.retrieveLabelImage`, `OCRMetadataManager.setMetadataBatch`, and the getters
  of `OCRResult`, `BarcodeResult`, `TextBlock`.
- **Window title** `Batch OCR Processing`, and the OCR dialog's title from `strings.properties`:
  saved window positions are keyed on the title.

No measurement is written; the only write is user metadata on project entries.
