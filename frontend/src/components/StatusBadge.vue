<script setup>
import { label, tone } from '../lib/presentation'
defineProps({ status: String, text: String })
</script>

<template><span class="badge" :data-tone="tone(status)"><span class="badge-dot"></span>{{ text || label(status) }}</span></template>
