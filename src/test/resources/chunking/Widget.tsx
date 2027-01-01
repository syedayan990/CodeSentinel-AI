import React from "react";

type Props = { title: string };

export const Widget = ({ title }: Props) => (
  <section>
    <h2>{title}</h2>
  </section>
);

export function Panel({ children }: { children: React.ReactNode }) {
  return <div className="panel">{children}</div>;
}
