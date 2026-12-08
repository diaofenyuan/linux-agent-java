<template>
  <div class="toolbar">
    <el-button type="primary" @click="openEdit()">登记服务</el-button>
    <el-button @click="load">刷新</el-button>
    <div class="spacer" />
    <span class="muted">点击行打开服务详情</span>
  </div>

  <el-table v-loading="loading" :data="rows" size="small" border highlight-current-row @row-click="openDetail">
    <el-table-column prop="id" label="ID" min-width="140" show-overflow-tooltip />
    <el-table-column prop="name" label="名称" min-width="150" />
    <el-table-column prop="description" label="描述" min-width="200" show-overflow-tooltip />
    <el-table-column prop="state" label="状态" width="110">
      <template #default="{ row }">
        <el-tag v-if="row.state || row.status" size="small">{{ row.state || row.status }}</el-tag>
        <span v-else>-</span>
      </template>
    </el-table-column>
    <el-table-column label="操作" width="100">
      <template #default="{ row }">
        <el-button size="small" text type="primary" @click.stop="openEdit(row)">编辑服务</el-button>
      </template>
    </el-table-column>
  </el-table>

  <el-drawer v-model="detail.visible" :title="`服务：${detail.name}`" size="min(760px, 100vw)">
    <el-tabs v-model="detail.tab">
      <el-tab-pane label="配置变更" name="versions">
        <div class="toolbar">
          <el-button type="primary" size="small" @click="newVersionDraft">创建草稿</el-button>
          <el-button size="small" @click="loadVersions">刷新</el-button>
          <el-button size="small" :disabled="selected.length !== 2" @click="diffSelected">对比所选版本</el-button>
          <el-button size="small" @click="checkDrift">检测漂移</el-button>
        </div>
        <el-table
          v-loading="versionsLoading"
          :data="versions"
          size="small"
          border
          max-height="260"
          @selection-change="(sels: any[]) => (selected = sels)"
        >
          <el-table-column type="selection" width="42" />
          <el-table-column prop="id" label="版本 ID" min-width="110" show-overflow-tooltip />
          <el-table-column prop="comment" label="说明" min-width="100" show-overflow-tooltip />
          <el-table-column prop="created_at" label="创建时间" min-width="140">
            <template #default="{ row }">{{ fmtTs(row.created_at) }}</template>
          </el-table-column>
          <el-table-column prop="created_by" label="作者" min-width="80" show-overflow-tooltip />
          <el-table-column label="操作" width="174">
            <template #default="{ row }">
              <el-button size="small" text type="primary" @click="viewVersion(row)">内容</el-button>
              <el-button size="small" text type="primary" @click="openPreview(row.id, 'publish')">发布</el-button>
              <el-button size="small" text type="warning" @click="openPreview(row.id, 'rollback')">回滚</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="当前配置" name="read">
        <div class="toolbar"><el-button size="small" :loading="reading" @click="readConfig">读取当前配置</el-button></div>
        <template v-if="readResult">
          <div class="muted config-path">{{ readResult.path }}</div>
          <pre class="output config-content">{{ readResult.content }}</pre>
        </template>
      </el-tab-pane>

      <el-tab-pane label="生命周期与变更" name="lifecycle">
        <div class="toolbar">
          <el-select v-model="action" style="width: 160px">
            <el-option value="start" label="start" />
            <el-option value="stop" label="stop" />
            <el-option value="restart" label="restart" />
            <el-option value="enable" label="enable" />
            <el-option value="disable" label="disable" />
          </el-select>
          <el-button type="primary" @click="runLifecycle">执行</el-button>
        </div>
        <el-card header="变更记录" shadow="never">
          <el-table v-loading="changesLoading" :data="changes" size="small" border max-height="300">
            <el-table-column prop="ts" label="时间" min-width="160">
              <template #default="{ row }">{{ fmtTs(row.ts) || '-' }}</template>
            </el-table-column>
            <el-table-column prop="type" label="动作" min-width="104">
              <template #default="{ row }">{{ changeLabels[row.type] ?? row.type }}</template>
            </el-table-column>
            <el-table-column prop="operator" label="操作人" min-width="100" />
            <el-table-column label="详情" min-width="230" show-overflow-tooltip>
              <template #default="{ row }">{{ changeSummary(row.detail) }}</template>
            </el-table-column>
          </el-table>
        </el-card>
      </el-tab-pane>
    </el-tabs>
  </el-drawer>

  <el-dialog v-model="edit.visible" :title="form.id ? '编辑服务' : '登记服务'" width="min(560px, calc(100vw - 24px))">
    <el-form label-width="90px">
      <el-form-item label="名称"><el-input v-model="form.name" /></el-form-item>
      <el-form-item label="描述"><el-input v-model="form.description" /></el-form-item>
      <el-form-item label="配置文件路径">
        <el-input v-model="form.configPath" placeholder="服务端已有配置文件的路径" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="edit.visible = false">取消</el-button>
      <el-button type="primary" :loading="savingService" @click="saveService">保存</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="verDlg.visible" title="创建配置草稿" width="min(640px, calc(100vw - 24px))">
    <el-form label-position="top" v-loading="reading">
      <el-form-item label="配置内容">
        <el-input v-model="verDlg.content" type="textarea" :rows="12" spellcheck="false" class="config-editor" />
      </el-form-item>
      <el-form-item label="变更说明">
        <el-input v-model="verDlg.comment" placeholder="例如：调整服务端口" />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="verDlg.visible = false">取消</el-button>
      <el-button :loading="savingDraft" :disabled="reading" @click="saveVersion(false)">保存草稿</el-button>
      <el-button type="primary" :loading="savingDraft" :disabled="reading" @click="saveVersion(true)">保存并预览</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="viewDlg.visible" title="版本内容" width="min(640px, calc(100vw - 24px))">
    <div class="muted">{{ viewDlg.comment }}</div>
    <pre class="output config-content">{{ viewDlg.content }}</pre>
  </el-dialog>

  <el-dialog v-model="diffDlg.visible" :title="diffDlg.title" width="min(680px, calc(100vw - 24px))">
    <div v-loading="diffDlg.loading" class="diff-panel">
      <div v-if="diffDlg.path" class="muted config-path">{{ diffDlg.path }}</div>
      <el-alert v-if="diffDlg.stale" title="配置文件已变化，请重新预览。" type="warning" :closable="false" />
      <template v-else-if="diffDlg.data">
        <div class="toolbar diff-summary">
          <el-tag type="success" size="small">新增 {{ diffDlg.data.added }} 行</el-tag>
          <el-tag type="danger" size="small">删除 {{ diffDlg.data.removed }} 行</el-tag>
        </div>
        <pre v-if="diffDlg.data.added || diffDlg.data.removed" class="output diff-lines"><span
          v-for="(line, index) in diffDlg.data.lines"
          :key="index"
          :class="line.op"
        >{{ diffPrefix[line.op] }} {{ line.text }}</span></pre>
        <el-empty v-else description="配置内容一致" :image-size="48" />
      </template>
    </div>
    <template #footer>
      <el-button :disabled="diffDlg.applying" @click="diffDlg.visible = false">关闭</el-button>
      <el-button v-if="diffDlg.stale" type="primary" :loading="diffDlg.loading" @click="reloadPreview">重新预览</el-button>
      <el-button
        v-else-if="diffDlg.mode && diffDlg.revision"
        :type="diffDlg.mode === 'rollback' ? 'warning' : 'primary'"
        :loading="diffDlg.applying"
        :disabled="diffDlg.loading || !hasDiff"
        @click="applyConfig"
      >{{ diffDlg.mode === 'rollback' ? '确认回滚' : '确认发布' }}</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import api, { type ConfigDiff } from '@/api'
import { ApiError } from '@/api/http'
import { fmtTs } from '@/utils/time'

type ConfigMode = 'publish' | 'rollback'

const diffPrefix = { add: '+', remove: '−', same: ' ' }
const changeLabels: Record<string, string> = {
  service_create: '登记服务',
  service_update: '更新服务',
  config_save: '保存草稿',
  config_publish: '发布配置',
  config_rollback: '回滚配置',
  lifecycle: '生命周期',
}

const loading = ref(false)
const reading = ref(false)
const savingService = ref(false)
const savingDraft = ref(false)
const rows = ref<Record<string, any>[]>([])
const selected = ref<Record<string, any>[]>([])
const versions = ref<Record<string, any>[]>([])
const versionsLoading = ref(false)
const changes = ref<Record<string, any>[]>([])
const changesLoading = ref(false)
const readResult = ref<{ path: string; content: string } | null>(null)
const action = ref('restart')

const detail = reactive({ visible: false, id: '', name: '', tab: 'versions' })
const edit = reactive({ visible: false })
const form = reactive({ id: '', name: '', description: '', configPath: '' })
const verDlg = reactive({ visible: false, content: '', comment: '', crlf: false })
const viewDlg = reactive({ visible: false, content: '', comment: '' })
const diffDlg = reactive({
  visible: false,
  title: '',
  loading: false,
  applying: false,
  stale: false,
  mode: null as ConfigMode | null,
  serviceId: '',
  versionId: '',
  revision: '',
  path: '',
  data: null as ConfigDiff | null,
})
const hasDiff = computed(() => Boolean(diffDlg.data?.added || diffDlg.data?.removed))

function changeSummary(data: Record<string, unknown> = {}) {
  if (data.version_id) {
    return [
      `版本 ${data.version_id}`,
      data.previous_version_id && `原版本 ${data.previous_version_id}`,
      data.result === 'success' && '成功',
      data.comment && data.comment !== 'null' && data.comment,
    ].filter(Boolean).join(' · ')
  }
  return String(data.action ?? data.name ?? '—')
}

async function load() {
  loading.value = true
  try {
    const res = await api.services.list()
    rows.value = (Array.isArray(res) ? res : res.services ?? []) as Record<string, any>[]
  } finally {
    loading.value = false
  }
}

function openEdit(row?: Record<string, any>) {
  Object.assign(form, {
    id: row?.id ?? '',
    name: row?.name ?? '',
    description: row?.description ?? '',
    configPath: row?.config_path ?? '',
  })
  edit.visible = true
}

async function saveService() {
  if (!form.name.trim()) {
    ElMessage.warning('请填写服务名称')
    return
  }
  savingService.value = true
  try {
    await api.services.upsert({
      ...(form.id ? { id: form.id } : {}),
      name: form.name.trim(),
      description: form.description,
      config_path: form.configPath.trim(),
    })
    ElMessage.success('已保存')
    edit.visible = false
    await load()
  } catch {
    // 请求错误由统一拦截器展示。
  } finally {
    savingService.value = false
  }
}

async function openDetail(row: Record<string, any>) {
  detail.id = row.id
  detail.name = row.name
  detail.visible = true
  detail.tab = 'versions'
  readResult.value = null
  changes.value = []
  versions.value = []
  selected.value = []
  await Promise.all([loadVersions(), loadChanges()])
}

async function loadVersions() {
  if (!detail.id) return
  versionsLoading.value = true
  try {
    const res = await api.services.versions(detail.id)
    versions.value = [...(Array.isArray(res) ? res : res.versions ?? [])].reverse()
  } finally {
    versionsLoading.value = false
  }
}

async function loadChanges() {
  if (!detail.id) return
  changesLoading.value = true
  try {
    const res = await api.services.changes({ service_id: detail.id, limit: 100 })
    changes.value = (Array.isArray(res) ? res : res.changes ?? []) as Record<string, any>[]
  } finally {
    changesLoading.value = false
  }
}
async function newVersionDraft() {
  await readConfig()
  if (!readResult.value) return
  const content = readResult.value.content
  verDlg.content = content.replace(/\r\n/g, '\n')
  verDlg.crlf = content.includes('\r\n') && !content.replace(/\r\n/g, '').includes('\n')
  verDlg.comment = ''
  verDlg.visible = true
}

async function saveVersion(preview: boolean) {
  savingDraft.value = true
  try {
    const version = await api.services.saveVersion({
      service_id: detail.id,
      content: verDlg.crlf ? verDlg.content.replace(/\n/g, '\r\n') : verDlg.content,
      comment: verDlg.comment.trim(),
    })
    ElMessage.success('草稿已保存')
    verDlg.visible = false
    if (preview) await openPreview(version.id, 'publish')
    await Promise.all([loadVersions(), loadChanges()])
  } catch {
    // 请求错误由统一拦截器展示。
  } finally {
    savingDraft.value = false
  }
}

async function viewVersion(row: Record<string, any>) {
  try {
    const version = await api.services.versionDetail(row.id)
    Object.assign(viewDlg, { visible: true, content: version.content, comment: version.comment })
  } catch {
    // 请求错误由统一拦截器展示。
  }
}

async function diffSelected() {
  const [newer, older] = versions.value.filter((version) => selected.value.some((row) => row.id === version.id))
  try {
    const diff = await api.services.diff(older.id, newer.id)
    showDiff(`版本对比 ${older.id} → ${newer.id}`, diff)
  } catch {
    // 请求错误由统一拦截器展示。
  }
}

async function checkDrift() {
  try {
    const result = await api.services.drift(detail.id, selected.value[0]?.id)
    if (!result.drifted) {
      ElMessage.success('当前配置与基准版本一致')
      return
    }
    const lines: ConfigDiff['lines'] = result.diff
    showDiff(`配置漂移 · ${result.baseline_version_id}`, {
      lines,
      added: lines.filter((line) => line.op === 'add').length,
      removed: lines.filter((line) => line.op === 'remove').length,
    })
  } catch {
    // 请求错误由统一拦截器展示。
  }
}

function showDiff(title: string, data: ConfigDiff | null) {
  Object.assign(diffDlg, {
    title, data, visible: true, stale: false, mode: null, path: '', revision: '',
  })
}

async function openPreview(versionId: string, mode: ConfigMode) {
  showDiff(`${mode === 'publish' ? '发布预览' : '回滚预览'} · ${versionId}`, null)
  Object.assign(diffDlg, { versionId, mode, serviceId: detail.id })
  await reloadPreview()
}

async function reloadPreview() {
  diffDlg.loading = true
  try {
    const preview = await api.services.previewConfig(diffDlg.serviceId, diffDlg.versionId)
    Object.assign(diffDlg, { data: preview, path: preview.path, revision: preview.base_revision, stale: false })
  } catch {
    diffDlg.visible = false
  } finally {
    diffDlg.loading = false
  }
}

async function applyConfig() {
  const rollback = diffDlg.mode === 'rollback'
  const body = {
    service_id: diffDlg.serviceId,
    version_id: diffDlg.versionId,
    base_revision: diffDlg.revision,
  }
  diffDlg.applying = true
  try {
    if (rollback) await api.services.rollback(body)
    else await api.services.publishConfig(body)
    diffDlg.visible = false
    ElMessage.success(rollback ? '配置已回滚' : '配置已发布')
    detail.tab = 'read'
    await Promise.all([readConfig(), loadVersions(), loadChanges()])
  } catch (error) {
    if (error instanceof ApiError && error.code === 'config_changed') diffDlg.stale = true
  } finally {
    diffDlg.applying = false
  }
}

async function readConfig() {
  reading.value = true
  readResult.value = null
  try {
    readResult.value = await api.services.readConfig(detail.id)
  } catch {
    // 请求错误由统一拦截器展示。
  } finally {
    reading.value = false
  }
}

async function runLifecycle() {
  await api.services.lifecycle({ service_id: detail.id, action: action.value })
  ElMessage.success(`已执行 ${action.value}`)
  await loadChanges()
}

onMounted(load)
</script>

<style scoped>
.muted {
  color: var(--text-secondary);
  font-size: 12px;
}

.config-path {
  overflow-wrap: anywhere;
  margin-bottom: 10px;
}

.config-content,
.diff-lines {
  max-height: 50vh;
  overflow: auto;
  white-space: pre;
}

.config-editor :deep(textarea) {
  font-family: var(--font-mono);
}

.diff-panel {
  min-height: 72px;
}

.diff-summary {
  margin-bottom: 8px;
}

.diff-lines span {
  display: block;
  min-height: 1.5em;
}

.diff-lines .add {
  color: var(--el-color-success-dark-2);
  background: var(--el-color-success-light-9);
}

.diff-lines .remove {
  color: var(--el-color-danger-dark-2);
  background: var(--el-color-danger-light-9);
}
</style>
