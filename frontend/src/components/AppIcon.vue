<script setup lang="ts">
import { computed } from 'vue'
import {
  Menu, Folder, FolderOpen, Circle, FileText, LayoutGrid, Database, Cpu, Sigma, BookOpen, LayoutDashboard,
  Sparkles, Wand2, NotebookPen, ChartColumn, RotateCcw, Layers, Library, Palette, Settings, Users, Shield,
  MessageSquare, Search, Plus, Trash2, Pencil, Undo2, Upload, Download, X, Check, ChevronRight, ChevronDown,
  ChevronLeft, FolderPlus, FolderInput, FolderOutput, BookMarked, FileQuestion, ListChecks, PanelLeft, Sun, Moon,
  LogOut, KeyRound, Paperclip, Eye, Send, Pin, Star, Tag, Clock, AlertTriangle, GripVertical, Copy, MoveRight,
  SquarePen, RefreshCw, Home, Inbox, FileSpreadsheet, FileDown, ArrowLeft, Maximize2, Minimize2, Filter,
  Bookmark, Play, Pause, SquareCheck, CircleCheck, CircleX, SkipForward, Info, Link2, Lock, Unlock, Save,
  MoreHorizontal, ChevronUp, Ellipsis, Archive, GraduationCap, Target, ListOrdered, Flag, Compass, ArrowUp, ArrowDown,
  ThumbsUp, Heart, ImagePlus,
} from '@lucide/vue'

const ICONS: Record<string, any> = {
  Menu, Folder, FolderOpen, Circle, FileText, LayoutGrid, Database, Cpu, Sigma, BookOpen, LayoutDashboard,
  Sparkles, Wand2, NotebookPen, ChartColumn, RotateCcw, Layers, Library, Palette, Settings, Users, Shield,
  MessageSquare, Search, Plus, Trash2, Pencil, Undo2, Upload, Download, X, Check, ChevronRight, ChevronDown,
  ChevronLeft, FolderPlus, FolderInput, FolderOutput, BookMarked, FileQuestion, ListChecks, PanelLeft, Sun, Moon,
  LogOut, KeyRound, Paperclip, Eye, Send, Pin, Star, Tag, Clock, AlertTriangle, GripVertical, Copy, MoveRight,
  SquarePen, RefreshCw, Home, Inbox, FileSpreadsheet, FileDown, ArrowLeft, Maximize2, Minimize2, Filter,
  Bookmark, Play, Pause, SquareCheck, CircleCheck, CircleX, SkipForward, Info, Link2, Lock, Unlock, Save,
  MoreHorizontal, ChevronUp, Ellipsis, Archive, GraduationCap, Target, ListOrdered, Flag, Compass, ArrowUp, ArrowDown,
  ThumbsUp, Heart, ImagePlus,
  // 常见别名兜底
  Dashboard: LayoutDashboard, ChartBar: ChartColumn, BarChart: ChartColumn, File: FileText, Doc: FileText,
  Bot: Sparkles, Robot: Sparkles, Magic: Wand2, Edit: Pencil, Edit3: SquarePen, Delete: Trash2, PlusCircle: Plus,
  List: Menu, Grid: LayoutGrid, Card: LayoutGrid, Note: NotebookPen, StickyNote: NotebookPen, Brain: Sparkles,
}

const props = withDefaults(defineProps<{ name?: string | null; size?: number | string }>(), { size: 18 })
const comp = computed(() => {
  const n = props.name || 'Bookmark'
  if (n === 'Circle' || n === 'circle') return Bookmark
  return ICONS[n] || ICONS[n.charAt(0).toUpperCase() + n.slice(1)] || Bookmark
})
</script>

<template>
  <component :is="comp" :size="Number(size)" :stroke-width="1.85" />
</template>

