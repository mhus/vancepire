<script setup lang="ts">
/**
 * Vancepire brand mark — mathematical double-struck small "v" (U+1D567),
 * outlined from STIX Two Math so it renders identically on every device
 * without relying on a math font being installed. {@code fill="currentColor"}
 * lets the consumer tint it via CSS (text-primary, opacity-70, …).
 *
 * <p>Sizing is purely a function of the parent's font-size and the
 * {@link Props.size} prop — the SVG itself has no width/height
 * attribute so flex/grid layouts can scale it freely. Aspect ratio is
 * preserved (515:506, the glyph's bounding box plus padding).
 *
 * <p>The path is the glyph outline; do not edit by hand.
 */
interface Props {
  /** Logical size; maps to a Tailwind text-* class for the SVG height. */
  size?: 'sm' | 'md' | 'lg' | 'xl';
}

const props = withDefaults(defineProps<Props>(), { size: 'md' });

const sizeClass: Record<NonNullable<Props['size']>, string> = {
  sm: 'h-5',   // ~20px — topbar inline
  md: 'h-8',   // ~32px — section headers
  lg: 'h-16',  // ~64px — login form
  xl: 'h-32',  // ~128px — splash / hero
};
</script>

<template>
  <svg
    xmlns="http://www.w3.org/2000/svg"
    viewBox="0 0 515 506"
    :class="['inline-block align-middle', sizeClass[props.size]]"
    aria-label="Vancepire"
    role="img"
  >
    <path
      fill="currentColor"
      transform="matrix(1 0 0 -1 16 481)"
      d="M474 456H426L299 96H296L170 455H9L174 0H311ZM270 42H204L73 412H139Z"
    />
  </svg>
</template>
