# Landing film media credits

The landing film uses four edited Pexels clips under the [Pexels License](https://www.pexels.com/license/). Pexels says its videos are free to use and modify, and gives websites, e-commerce and product promotion as examples; attribution is not required. Credit is recorded here for provenance. The edit does not imply that creators or depicted people endorse StockRescue. The selected frames were reviewed for visible faces, logos and legible third-party marks.

| Source | Creator | Edit |
| --- | --- | --- |
| [Close-up Video of Fresh Harvested Tomatoes](https://www.pexels.com/video/close-up-video-of-fresh-harvested-tomatoes-8675105/) | Amar Preciado | Desktop and mobile opening, close-up produce on a processing conveyor |
| [Automated Peach Sorting in Processing Plant](https://www.pexels.com/video/automated-peach-sorting-in-processing-plant-32625691/) | Jonathan David | Desktop sorting sequence |
| [Fresh Oranges Falling from the Conveyor Machine](https://www.pexels.com/video/fresh-oranges-falling-from-the-conveyor-machine-10576691/) | Thiago Zanutim Lucas | Desktop and mobile closing, close-up produce on a conveyor |
| [Person Checking Vegetables in the Supermarket](https://www.pexels.com/video/person-checking-vegetables-in-the-supermarket-8801819/) | Mike Jones | Mobile retail handling sequence; hands and produce only |

Source clips are kept outside Git in `.tools/sr007-p05-source/`. SHA-256 checks in the encoding script prevent accidentally replacing them with unreviewed files:

| Local source file | SHA-256 |
| --- | --- |
| `pexels-8675105.mp4` | `1ed30184bd767d51d651c7fe4d1e3befc8399fd46529d28bfe718f3f9ad27ba3` |
| `pexels-32625691.mp4` | `8c1dbb3b40c102c798bfc20173d6776ca0a9c3fd310f1ac565f707a82b114efc` |
| `pexels-10576691.mp4` | `587f4262e7dd7877801bd62cb14dfecfa663e5d61140928a738b3617f4236424` |
| `pexels-8801819.mp4` | `7403d99e91a17818a047a6e67a01aaf1111e1ff829a3db648da583c7f72b8ab5` |

## Encoded files

`scripts/media/encode-landing-film.ps1` trims and concatenates the reviewed clips, removes all source audio, converts to 24 fps and validates codec, dimensions, duration and size with FFprobe. It uses FFmpeg 9.1 with the `libx264`, `libvpx-vp9` and `libwebp` encoders.

The editorial journey chapter uses one 6-second still from the reviewed peach-sorting clip by Jonathan David; the same script creates and validates its local WebP derivative.

| Output in `frontend/public/media/` | Codec and dimensions | Duration | Measured size |
| --- | --- | ---: | ---: |
| `landing-film.mp4` | H.264, 1920 × 1080 | 20.00 s | 4,598,798 bytes |
| `landing-film.webm` | VP9, 1280 × 720 | 20.00 s | 4,941,579 bytes |
| `landing-film-mobile.mp4` | H.264, 540 × 960 | 18.71 s | 923,753 bytes |
| `landing-film-poster.webp` | WebP, 1920 × 1080 | Still | 74,462 bytes |
| `landing-journey-still.webp` | WebP, 960 × 1024 | Still | 40,966 bytes |

All video outputs are silent. Each desktop encoding is below 5 MiB and the mobile encoding is below 2 MiB. The page requests these local files only; no external media host is used at runtime.
