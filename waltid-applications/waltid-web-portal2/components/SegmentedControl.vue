<script setup lang="ts" generic="T extends string | boolean">
defineProps<{
  label: string;
  disabled?: boolean;
  options: readonly { label: string; value: T; disabled?: boolean }[];
}>();
const selected = defineModel<T>({ required: true });
const name = useId();
</script>

<template>
  <fieldset :disabled="disabled">
    <legend class="form-label">{{ label }}</legend>
    <div class="inline-flex rounded-lg border border-[--color-border-strong] bg-white p-1">
      <label v-for="option in options" :key="option.label">
        <input v-model="selected" :name="name" :value="option.value" :disabled="option.disabled" type="radio" class="peer sr-only" />
        <span class="block cursor-pointer rounded-md px-3 py-1.5 text-sm font-medium text-[--color-text-muted] transition-colors hover:text-[--color-text] peer-checked:bg-slate-900 peer-checked:text-white peer-focus-visible:outline peer-focus-visible:outline-2 peer-focus-visible:outline-offset-2 peer-disabled:cursor-not-allowed peer-disabled:text-gray-300">
          {{ option.label }}
        </span>
      </label>
    </div>
  </fieldset>
</template>
