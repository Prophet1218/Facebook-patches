# Facebook Patches

Personal patches for Morphe Manager.

## ❓ About

Liquid glass patches for Facebook: the same glass tab bar as the Lucent, Iris and Vitra apps.
Made to be used together with [Hushfacebook](https://github.com/SysAdminDoc/Hushfacebook).

### How to use these patches

Click the button below, or manually add this repo url to Morphe Manager: https://github.com/Prophet1218/Facebook-patches

<a href="https://morphe.software/add-source?github=Prophet1218/Facebook-patches">
  <img src=".github/assets/add-to-morphe.svg" alt="Add to Morphe" height="48">
</a>

Patch Facebook with both sources: everything you use from Hushfacebook, plus `Liquid glass tab bar` from here.
In Hushfacebook's settings turn off `Rounded tab bar` and `Glass tab bar`; this bar takes their place.
Keep `See-through bars` on, so every page runs under the glass.

## 🩹 Patches list

<!-- PATCHES_START -->
<!-- PATCHES_END -->

### 🛠️ Building locally

- Run `./gradlew buildAndroid`
- The built patches .mpp file is found in `patches/build/libs/patches-*.mpp`
- Patch the mpp file using [Morphe-Desktop](https://github.com/MorpheApp/morphe-desktop)
  like any other patch bundle.

See the [Morphe documentation](https://github.com/MorpheApp/morphe-documentation) for more information.

## 📜 License

Facebook Patches are licensed under the [GNU General Public License v3.0](LICENSE)
