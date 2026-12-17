import { appContext } from 'rapp'
import { AudioControlScene } from './AudioControlScene'

export function main(_argv: string[]) {
  return appContext.runScene(AudioControlScene, { on: 'glasses' })
}
