import React from 'react'
import {
  Activity,
  AlertTriangle,
  ArrowDown,
  ArrowLeft,
  ArrowRight,
  ArrowUp,
  BookOpen,
  BookText,
  Bookmark,
  Braces,
  Bug,
  Check,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  ClipboardPaste,
  Clock,
  CloudDownload,
  Code2,
  Columns2,
  Compass,
  Cookie,
  Copy,
  Download,
  ExternalLink,
  Eye,
  EyeOff,
  FileDown,
  FileText,
  Folder,
  Globe,
  History,
  Home,
  Image,
  KeyRound,
  LayoutGrid,
  Library,
  List,
  LogOut,
  Maximize2,
  Menu,
  Moon,
  MoreHorizontal,
  PanelLeft,
  Pause,
  Pencil,
  Pin,
  PinOff,
  Play,
  Plus,
  Radio,
  RefreshCw,
  Rss,
  Save,
  Search,
  Send,
  Server,
  Settings,
  SkipBack,
  SkipForward,
  SlidersHorizontal,
  Sparkles,
  Square,
  Star,
  Sun,
  TabletSmartphone,
  Trash2,
  Upload,
  Volume2,
  VolumeX,
  Wifi,
  X,
  type LucideProps,
} from 'lucide-react'

export type IconName =
  | 'activity'
  | 'alert'
  | 'arrowDown'
  | 'arrowLeft'
  | 'arrowRight'
  | 'arrowUp'
  | 'book'
  | 'bookOpen'
  | 'bookmark'
  | 'braces'
  | 'bug'
  | 'check'
  | 'checkCircle'
  | 'chevronDown'
  | 'chevronRight'
  | 'close'
  | 'cloudDownload'
  | 'code'
  | 'columns'
  | 'compass'
  | 'cookie'
  | 'copy'
  | 'paste'
  | 'device'
  | 'download'
  | 'edit'
  | 'externalLink'
  | 'eye'
  | 'eyeOff'
  | 'file'
  | 'folder'
  | 'globe'
  | 'grid'
  | 'history'
  | 'home'
  | 'image'
  | 'importFile'
  | 'key'
  | 'library'
  | 'list'
  | 'logOut'
  | 'maximize'
  | 'menu'
  | 'more'
  | 'moon'
  | 'panelLeft'
  | 'pin'
  | 'pinOff'
  | 'plus'
  | 'refresh'
  | 'rss'
  | 'save'
  | 'search'
  | 'send'
  | 'server'
  | 'settings'
  | 'sliders'
  | 'source'
  | 'sparkles'
  | 'star'
  | 'sun'
  | 'trash'
  | 'upload'
  | 'volume2'
  | 'volumeX'
  | 'play'
  | 'pause'
  | 'skipBack'
  | 'skipForward'
  | 'stop'
  | 'clock'
  | 'wifi'

const ICONS: Record<IconName, React.ComponentType<LucideProps>> = {
  activity: Activity,
  alert: AlertTriangle,
  arrowDown: ArrowDown,
  arrowLeft: ArrowLeft,
  arrowRight: ArrowRight,
  arrowUp: ArrowUp,
  book: BookText,
  bookOpen: BookOpen,
  bookmark: Bookmark,
  braces: Braces,
  bug: Bug,
  check: Check,
  checkCircle: CheckCircle2,
  chevronDown: ChevronDown,
  chevronRight: ChevronRight,
  close: X,
  cloudDownload: CloudDownload,
  code: Code2,
  columns: Columns2,
  compass: Compass,
  cookie: Cookie,
  copy: Copy,
  paste: ClipboardPaste,
  device: TabletSmartphone,
  download: Download,
  edit: Pencil,
  externalLink: ExternalLink,
  eye: Eye,
  eyeOff: EyeOff,
  file: FileText,
  folder: Folder,
  globe: Globe,
  grid: LayoutGrid,
  history: History,
  home: Home,
  image: Image,
  importFile: FileDown,
  key: KeyRound,
  library: Library,
  list: List,
  logOut: LogOut,
  maximize: Maximize2,
  menu: Menu,
  more: MoreHorizontal,
  moon: Moon,
  panelLeft: PanelLeft,
  pin: Pin,
  pinOff: PinOff,
  plus: Plus,
  refresh: RefreshCw,
  rss: Rss,
  save: Save,
  search: Search,
  send: Send,
  server: Server,
  settings: Settings,
  sliders: SlidersHorizontal,
  source: Radio,
  sparkles: Sparkles,
  star: Star,
  sun: Sun,
  trash: Trash2,
  upload: Upload,
  volume2: Volume2,
  volumeX: VolumeX,
  play: Play,
  pause: Pause,
  skipBack: SkipBack,
  skipForward: SkipForward,
  stop: Square,
  clock: Clock,
  wifi: Wifi,
}

export function Icon({
  name,
  size = 16,
  strokeWidth = 1.75,
  ...props
}: { name: IconName } & LucideProps) {
  const Component = ICONS[name]
  return <Component size={size} strokeWidth={strokeWidth} aria-hidden="true" {...props} />
}
