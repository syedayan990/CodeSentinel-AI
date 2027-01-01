export interface User {
  id: string;
  greet(name: string): string;
}

export type Point = {
  x: number;
  y: number;
};

export type Id = string | number;

export enum Color {
  Red = "RED",
  Blue = "BLUE",
}

export function first<T>(items: T[]): T | undefined {
  return items[0];
}

export class Repo<T extends { id: string }> {
  private readonly items: T[] = [];

  constructor(private readonly name: string) {}

  public async find(id: string): Promise<T | undefined> {
    return this.items.find((i) => i.id === id);
  }

  protected abstract save(item: T): void;
}

namespace Geometry {
  export function area(p: Point): number {
    return p.x * p.y;
  }
}

export class UserApi {
  async getUser(id: string): Promise<{ name: string }> {
    return { name: id };
  }
}

export function load(): Record<string, { id: number }> {
  return {};
}

function point(): { x: number } {
  return { x: 1 };
}
