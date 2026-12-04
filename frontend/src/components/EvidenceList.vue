<script setup>
import { inject, ref } from 'vue'
import { BookOpen, Download, ExternalLink, FileText } from '@lucide/vue'
import { checkedLink, locationLabel } from '../lib/presentation'

defineProps({ items: { type: Array, default: () => [] }, compact: Boolean })
const { api, projectName, openDocument } = inject('workspace')
const error = ref('')

async function download(item) {
  error.value = ''
  try { await api.download(item.fileUrl, item.title) }
  catch (failure) { error.value = failure.message }
}
</script>

<template>
  <div class="evidence-list">
    <p v-if="error" role="alert" class="notice danger">{{ error }}</p>
    <div v-if="!items.length" class="empty-panel small"><BookOpen :size="25" /><p>暂无引用证据</p></div>
    <article v-for="(item, index) in items" :key="item.evidenceId" class="evidence-item">
      <div class="evidence-title"><span class="evidence-index">{{ index + 1 }}</span><h3>{{ item.title }}</h3></div>
      <p class="metadata">{{ projectName(item.projectKey) }} · V{{ item.versionNo }} · {{ locationLabel(item.anchor) }}</p>
      <blockquote v-if="!compact && item.excerpt">{{ item.excerpt }}</blockquote>
      <div class="evidence-actions">
        <button class="text-button" type="button" @click="openDocument(item)"><FileText :size="15" />知识版本</button>
        <a v-if="checkedLink(item.originalUrl)" class="text-button" :href="checkedLink(item.originalUrl)" target="_blank" rel="noopener noreferrer"><ExternalLink :size="15" />公开出处</a>
        <button v-else class="text-button" type="button" @click="download(item)"><Download :size="15" />原文件</button>
      </div>
    </article>
  </div>
</template>
